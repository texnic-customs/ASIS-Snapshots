//! All pages of the artist's own releases, independent of the short profile
//! preview. Paging uses raw response counts, never filtered shelf lengths.
use super::{album_card, get, result, Card, Value, RELEASES_PAGE};
use std::collections::HashSet;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Kind {
    #[default]
    Album,
    Ep,
    Single,
    Also,
}

impl Kind {
    pub const ALL: [Self; 4] = [Self::Album, Self::Ep, Self::Single, Self::Also];

    pub fn title(self) -> &'static str {
        match self {
            Self::Album => "Альбомы",
            Self::Ep => "EP",
            Self::Single => "Синглы",
            Self::Also => "Сборники и участие",
        }
    }

    pub fn key(self) -> &'static str {
        match self {
            Self::Album => "artist:albums",
            Self::Ep => "artist:ep",
            Self::Single => "artist:singles",
            Self::Also => "artist:also",
        }
    }
}

fn number(v: &Value) -> Option<u64> {
    v.as_u64().or_else(|| v.as_str()?.parse().ok())
}

fn ep_marker(name: &str, suffix: bool) -> bool {
    let lower = name.to_lowercase().replace("e.p.", "ep").replace("e.p", "ep");
    let words: Vec<_> = lower.split(|c: char| !c.is_alphanumeric()).filter(|v| !v.is_empty()).collect();
    words.iter().enumerate().any(|(i,w)| {
        let marker=matches!(*w, "ep" | "extendedplay" | "minialbum" | "миниальбом");
        let pair=matches!((i.checked_sub(1).map(|p|words[p]),*w),
            (Some("extended"), "play") | (Some("mini"), "album") | (Some("мини"), "альбом"));
        (marker || pair) && (!suffix || i+1==words.len())
    })
}

fn classify(v: &Value) -> Kind {
    let types = ["type", "albumType", "releaseType"].map(|k| v[k].as_str().unwrap_or("").trim().to_lowercase());
    let first=types.iter().find(|t|!t.is_empty()).map(String::as_str).unwrap_or("");
    if first=="compilation" || v["compilation"] == true {return Kind::Also;}
    if matches!(first,"podcast"|"audiobook") {return Kind::Album;}
    if types.iter().any(|t| ep_marker(t,false)) || ["version", "edition"].iter()
        .any(|k| v[*k].as_str().is_some_and(|text|ep_marker(text,false)))
        || v["title"].as_str().is_some_and(|text|ep_marker(text,true)) {
        return Kind::Ep;
    }
    let single=first=="single";
    if !single && !first.is_empty() {return Kind::Album;}
    let count = number(&v["trackCount"]).or_else(|| number(&v["tracksCount"])).or_else(||
        v["volumes"].as_array().map(|vols| vols.iter().filter_map(Value::as_array).map(|a| a.len() as u64).sum())
    );
    match count.unwrap_or(0) {
        1..=3 => Kind::Single,
        4..=6 => Kind::Ep,
        0 if single => Kind::Single,
        _ => Kind::Album,
    }
}

#[derive(Clone, Debug, Default)]
pub struct Groups {
    shelves: [Vec<Card>; 4],
    pub complete: bool,
    pub failed: bool,
}

impl Groups {
    pub fn cards(&self, kind: Kind) -> &[Card] { &self.shelves[kind as usize] }
    pub fn iter(&self) -> impl Iterator<Item=&Card> { self.shelves.iter().flatten() }

    pub fn brief(v: &Value) -> Self {
        let mut groups = Self::default();
        let mut seen = HashSet::new();
        for (field, also) in [("albums", false), ("lastReleases", false), ("alsoAlbums", true)] {
            for item in v[field].as_array().into_iter().flatten() {
                groups.push(item, also, &mut seen);
            }
        }
        groups
    }

    fn push(&mut self, item: &Value, also: bool, seen: &mut HashSet<String>) {
        let v = item.get("album").filter(|a| a.is_object()).unwrap_or(item);
        let Some(mut card) = album_card(v) else {return};
        if !seen.insert(card.id.clone()) {return;}
        let kind = if also {Kind::Also} else {classify(v)};
        if !also && matches!(kind, Kind::Ep | Kind::Single | Kind::Album)
            && !matches!(v["type"].as_str(),Some("podcast"|"audiobook")) {
            let label = match kind {Kind::Ep => "EP", Kind::Single => "Сингл", _ => "Альбом"};
            card.subtitle = number(&v["year"]).filter(|n| *n>0).map(|y| if kind==Kind::Album {y.to_string()} else {format!("{y} · {label}")})
                .unwrap_or_else(|| label.into());
        }
        self.shelves[kind as usize].push(card);
    }

    // The full endpoint determines the type. The short response can still
    // contain exclusives or local entries absent from the paged response.
    pub fn supplement(&mut self, other: Self) {
        let mut seen: HashSet<_> = self.iter().map(|c|c.id.clone()).collect();
        for (dst, src) in self.shelves.iter_mut().zip(other.shelves) {
            dst.extend(src.into_iter().filter(|c| seen.insert(c.id.clone())));
        }
    }

    pub fn local(&mut self, cards: impl IntoIterator<Item=Card>) {
        let mut seen: HashSet<_> = self.iter().map(|c|c.id.clone()).collect();
        for card in cards {
            if !seen.insert(card.id.clone()) {continue;}
            let kind = if let Some(raw)=crate::uncensor::catalog_album_json(&card.id) {classify(&raw)}
                else if card.subtitle.ends_with("Сингл") {Kind::Single}
                else if card.subtitle.ends_with("Сборник") {Kind::Also}
                else if ep_marker(&card.title,true) {Kind::Ep}
                else {Kind::Album};
            self.shelves[kind as usize].push(card);
        }
    }
}

fn collect_pages(also: bool, mut fetch: impl FnMut(u64) -> Result<Value,String>) -> Result<Groups,String> {
    let mut groups = Groups::default();
    let mut seen = HashSet::new();
    let mut previous = HashSet::new();
    let mut consumed=0u64;
    // The cap only guards an endpoint that continually returns unrelated data.
    for page in 0..1000 {
        let response=match fetch(page) {
            Ok(v)=>v,
            Err(e) if page==0 =>return Err(e),
            Err(_) =>break,
        };
        let v=result(&response);
        let Some(items)=v["albums"].as_array().or_else(||v.as_array()) else {
            if page==0 {return Err("Нет списка релизов".into());}
            break;
        };
        let total=number(&v["pager"]["total"]).or_else(|| number(&v["total"]));
        if items.is_empty() {
            groups.complete=total.is_none_or(|total|consumed>=total);
            break;
        }
        let fingerprint:Vec<_>=items.iter().map(|a|super::id_text(&a["id"]).or_else(||super::id_text(&a["album"]["id"]))).collect();
        if !previous.insert(fingerprint) {break;}
        for item in items { groups.push(item, also, &mut seen); }
        consumed+=items.len() as u64;
        let size=number(&v["pager"]["perPage"]).or_else(||number(&v["pager"]["pageSize"]))
            .filter(|n|*n>0).unwrap_or(RELEASES_PAGE);
        if v["lastPage"].as_bool().unwrap_or_else(||
            total.map_or((items.len() as u64)<size, |total|consumed>=total)) {
            groups.complete=true;
            break;
        }
    }
    Ok(groups)
}

pub fn load(id:&str, also:bool, by_year:bool, token:&str) -> Result<Groups,String> {
    if id.is_empty() || !id.bytes().all(|b|b.is_ascii_digit()) || crate::uncensor::is_synthetic_artist_id(id) {
        return Err("Для локального исполнителя нет сетевой дискографии".into());
    }
    let path=format!("artists/{id}/{}", if also {"also-albums"} else {"direct-albums"});
    let size=RELEASES_PAGE.to_string();
    collect_pages(also, |page| get(&path, &[("page",&page.to_string()),("page-size",&size),
        ("sort-by", if by_year {"year"} else {"rating"}),("sort-order","desc")],token))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn honors_metadata_and_uses_track_count_only_as_fallback() {
        for (v,expected) in [
            (json!({"type":"album","trackCount":3}),Kind::Album),
            (json!({"releaseType":"LP","trackCount":4}),Kind::Album),
            (json!({"type":"single","version":"EP","trackCount":2}),Kind::Ep),
            (json!({"title":"Short (E.P.)","type":"single","trackCount":3}),Kind::Ep),
            (json!({"title":"EP Collection","trackCount":18}),Kind::Album),
            (json!({"type":"audiobook","trackCount":1}),Kind::Album),
            (json!({"title":"Особенный (мини-альбом)"}),Kind::Ep),
            (json!({"albumType":"mini-album"}),Kind::Ep),
            (json!({"releaseType":"extended-play"}),Kind::Ep),
            (json!({"title":"Deep End","trackCount":"2"}),Kind::Single),
            (json!({"type":"single","trackCount":4}),Kind::Ep),
            (json!({"type":"single"}),Kind::Single),
            (json!({"trackCount":6}),Kind::Ep),
            (json!({"type":"single","trackCount":17}),Kind::Album),
            (json!({"trackCount":7}),Kind::Album),
            (json!({"type":"compilation","trackCount":2}),Kind::Also),
        ] {assert_eq!(classify(&v),expected,"{v}");}
    }

    #[test]
    fn full_discography_adds_missing_quazimodo_without_duplicate_cards() {
        let brief=Groups::brief(&json!({"albums":[{"id":"12","title":"Single","trackCount":1}],
            "lastReleases":[{"id":12,"title":"Single"}], "alsoAlbums":[{"id":90,"title":"Featuring"}]}));
        let mut pages=Vec::new();
        let mut groups=collect_pages(false,|page|{
            pages.push(page);
            let items=match page {
                0=>json!([{"id":12,"title":"Single","type":"single"},{"id":13,"title":"Short EP","year":2024}]),
                1=>json!([{"id":"13","title":"Short EP"},{"id":14}]),
                2=>json!([{"album":{"id":32271634,"title":"QUAZIMODO","trackCount":17,"year":2024}}]),
                _=>panic!("unexpected page")
            };
            Ok(json!({"result":{"pager":{"perPage":2,"total":"5"},"albums":items}}))
        }).unwrap();
        assert_eq!(pages,[0,1,2]);
        assert!(groups.complete);
        groups.supplement(brief);
        assert!(Kind::ALL.iter().all(|kind|groups.cards(*kind).len()==1));
        assert_eq!(groups.cards(Kind::Album)[0].id,"32271634");
        assert_eq!(groups.cards(Kind::Ep)[0].subtitle,"2024 · EP");
        assert_eq!(groups.cards(Kind::Also)[0].id,"90");
    }

    #[test]
    fn stale_repeated_pages_and_interruption_keep_previous_content() {
        for fail in [true,false] {
            let mut called=0;
            let groups=collect_pages(false,|page|{
                called+=1;
                if page!=0 && fail {return Err("offline".into());}
                Ok(json!({"pager":{"total":999},"albums":[{"id":1,"title":"Demo"}]}))
            }).unwrap();
            assert_eq!(called,2);
            assert!(!groups.complete);
            assert_eq!(groups.iter().count(),1);
        }
    }

    #[test]
    fn explicit_page_end_and_root_total_work_without_pager() {
        for last in [true,false] {
            let records=collect_pages(false,|page|{
                assert!(page<2);
                let mut v=json!({"albums":[{"id":page+1,"title":"Music","trackCount":15}]});
                if last {v["lastPage"]=json!(page==1);} else {v["total"]=json!("2");}
                Ok(v)
            }).unwrap();
            assert!(records.complete);
            assert_eq!(records.cards(Kind::Album).len(),2);
        }
        assert!(load("local:track",false,true,"").is_err());
    }

    #[test]
    fn participations_are_separate_and_short_pages_follow_the_actual_pager() {
        let records=collect_pages(true,|page|{
            let items=if page<2 {json!([{"id":page+1,"title":"Comp","trackCount":1}])} else {json!([])};
            Ok(json!({"pager":{"perPage":1},"albums":items}))
        }).unwrap();
        assert_eq!(records.cards(Kind::Also).len(),2);
        assert_eq!(records.cards(Kind::Single).len(),0);
        assert!(records.complete);
    }
}
