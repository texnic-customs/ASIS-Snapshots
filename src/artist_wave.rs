//! A wheel item ID is an analytics key. Only an artist credit identifies a station.
use crate::api::{self, Card, Playlist, Track, Wave};
use serde_json::Value;
use std::collections::HashSet;

fn numeric(id: &str) -> bool {
    (1..=18).contains(&id.len()) && !id.starts_with('0') && id.bytes().all(|c| c.is_ascii_digit())
}

fn artist_id(seed: &str) -> Option<&str> {
    let (kind, id) = seed.trim().split_once(':')?;
    (kind.eq_ignore_ascii_case("artist") && numeric(id)).then_some(id)
}

fn list(data: &Value) -> Vec<String> {
    data["seeds"].as_array().into_iter().flatten().filter_map(|s| {
        if let Some(text) = s.as_str() {
            return (!text.trim().is_empty()).then(|| text.trim().to_owned());
        }
        let kind = s["type"].as_str()?;
        let id = ["tag", "id", "value"].iter().find_map(|field| api::id_text(&s[*field]))?;
        Some(format!("{kind}:{id}"))
    }).collect()
}

fn name_key(s: &str) -> String {
    let s = s.trim();
    s.strip_prefix("Моя волна по артисту · ").or_else(|| s.strip_prefix("Волна по исполнителю "))
        .unwrap_or(s).trim_matches(['«', '»']).trim().to_lowercase()
}

fn artist_seeds(id: &str, seeds: &[String]) -> Vec<String> {
    let mut result = vec![format!("artist:{id}")];
    for seed in seeds {
        if ["setting", "activity:", "genre:", "mood:"].iter().any(|prefix| seed.starts_with(*prefix))
            && !result.contains(seed) {
            result.push(seed.clone());
        }
    }
    result
}

/// None skips an unusable card. An empty list means the artist must be
/// resolved by exact name on click, never sent to rotor as an empty request.
pub fn selection(data: &Value, title: &str) -> Option<Vec<String>> {
    let wave = &data["wave"];
    let agent = if data["agent"].is_object() { &data["agent"] } else { &wave["agent"] };
    let mut outer = list(data);
    let inner = list(wave);
    let original = if outer.is_empty() { &inner } else { &outer };
    if title.trim().to_lowercase() == "моя волна" || original.iter().any(|s| s.starts_with("multivibe:")) {
        return (!original.is_empty()).then(|| original.clone());
    }
    let typed = [&data["type"], &wave["type"], &agent["type"], &agent["title"], &data["subtitle"]]
        .iter().filter_map(|v| v.as_str()).any(|s| matches!(s.to_lowercase().as_str(), "артист" | "artist"));
    let mut explicit = HashSet::new();
    let mut add_id = |value: &Value, allow_bare: bool| {
        let Some(id) = api::id_text(value) else { return };
        if let Some(id) = artist_id(&id) {
            explicit.insert(id.to_owned());
        } else if allow_bare && numeric(&id) {
            explicit.insert(id);
        }
    };
    for value in [&data["artist"]["id"], &wave["artist"]["id"], &agent["artist"]["id"],
        &agent["data"]["artist"]["id"], &data["artistId"], &wave["artistId"], &agent["artistId"],
        &agent["data"]["artistId"]] {
        add_id(value, true);
    }
    add_id(&agent["id"], typed);
    add_id(&agent["data"]["id"], typed);
    let named = agent["name"].as_str().or(agent["data"]["name"].as_str())
        .is_some_and(|name| !name.trim().is_empty() && name_key(name) == name_key(title));
    let lookup = typed || agent["artist"].is_object() || data["artist"].is_object()
        || (named && original.first().is_some_and(|s| s == api::MY_WAVE));
    let fallback = original.clone();
    outer.extend(inner);
    let ids: HashSet<_> = outer.iter().filter_map(|seed| artist_id(seed)).collect();
    if explicit.len() > 1 {
        return Some(Vec::new());
    }
    if let Some(id) = explicit.iter().next() {
        if !ids.is_empty() && !ids.contains(id.as_str()) {
            return Some(Vec::new());
        }
        return Some(artist_seeds(id, &outer));
    }
    if ids.len() == 1 {
        return Some(artist_seeds(ids.into_iter().next()?, &outer));
    }
    if lookup || (ids.is_empty() && outer.iter().any(|s| s.starts_with("artist:"))) {
        return Some(Vec::new());
    }
    (!fallback.is_empty()).then_some(fallback)
}

fn exact_artist(name: &str, candidates: &[Card]) -> Result<String, String> {
    let key = name_key(name);
    let ids: HashSet<_> = candidates.iter()
        .filter(|card| !key.is_empty() && numeric(&card.id) && name_key(&card.title) == key)
        .map(|card| card.id.as_str()).collect();
    if ids.len() != 1 {
        return Err("Не удалось однозначно определить исполнителя".into());
    }
    Ok(ids.into_iter().next().unwrap().to_owned())
}

fn artist_queue(
    id: &str, mut radio: Vec<Track>, playable: impl Fn(&Track) -> bool,
    catalogue: impl FnOnce() -> Result<Vec<Track>, String>,
) -> Result<Vec<Track>, String> {
    let eligible = |t: &Track| !t.remember && playable(t);
    let credited = |t: &Track| t.artist_list.iter().any(|(_, artist)| artist == id);
    radio.retain(eligible);
    if let Some(index) = radio.iter().position(credited) {
        radio[..=index].rotate_right(1);
    } else {
        let first = catalogue()?.into_iter().find(|t| credited(t) && eligible(t))
            .ok_or("В подборке нет доступной записи этого исполнителя")?;
        radio.insert(0, first);
    }
    let mut seen = HashSet::new();
    radio.retain(|t| seen.insert(t.id.clone()));
    Ok(radio)
}

pub fn load(
    base: Vec<String>, title: Option<&str>, asked: Vec<String>, token: &str,
    playable: impl Fn(&Track) -> bool,
) -> Result<(Vec<String>, Wave), String> {
    let artist_ids: HashSet<_> = base.iter().filter_map(|s| artist_id(s)).collect();
    let artist = if base.is_empty() {
        let name = title.map(name_key).filter(|s| !s.is_empty()).ok_or("Нет имени исполнителя")?;
        let found = api::search_mixed(&name, "artist", None, 25, token)?;
        exact_artist(&name, &found.artists)?
    } else if artist_ids.len() == 1 && !base.iter().any(|s| s.starts_with("multivibe:")) {
        artist_ids.into_iter().next().unwrap().to_owned()
    } else {
        return Ok((base, api::wave_new(&asked, token)?));
    };
    let mut wave = api::wave_new(&artist_seeds(&artist, &asked), token)?;
    wave.tracks = artist_queue(&artist, wave.tracks, playable, || {
        api::playlist_tracks(&Playlist::artist(&artist, ""), token)
    })?;
    Ok((artist_seeds(&artist, &base), wave))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn agent_or_inner_seed_wins_over_personal_wave_and_analytics_id() {
        let data = json!({"id": 555, "seeds":["user:onyourwave"],
            "agent":{"type":"ARTIST", "id":12}, "wave":{"seeds":[{"type":"artist","tag":12},"mood:active"]}});
        assert_eq!(selection(&data, "Whywe").unwrap(), ["artist:12", "mood:active"]);
        let nested = json!({"seeds":["user:onyourwave"], "wave":{"seeds":["artist:12"]}});
        assert_eq!(selection(&nested, "Whywe").unwrap(), ["artist:12"]);
        let mood = json!({"agent":{"id":17}, "wave":{"seeds":["mood:sad"]}});
        assert_eq!(selection(&mood, "Грусть").unwrap(), ["mood:sad"]);
    }

    #[test]
    fn conflicting_artist_ids_must_resolve_to_one_exact_match() {
        let data = json!({"agent":{"type":"artist","id":9}, "wave":{"seeds":["artist:12"]}});
        assert!(selection(&data, "Whywe").unwrap().is_empty());
        let card = |id: &str, name: &str| Card { id: id.into(), title: name.into(), subtitle: String::new(), cover: None };
        assert_eq!(exact_artist("Whywe", &[card("9", "Whywe x"), card("12", "WHYWE")]).unwrap(), "12");
        assert!(exact_artist("Whywe", &[card("12", "Whywe"), card("9", "Whywe")]).is_err());
    }

    fn song(id: &str, artist: &str) -> Track {
        Track { id: id.into(), artist_list: vec![("Artist".into(), artist.into())], ..Track::default() }
    }

    #[test]
    fn artist_feature_plays_first_without_reordering_the_rest_or_losing_batch() {
        let mut feature = song("b", "9");
        feature.artist_list.push(("Whywe".into(), "12".into()));
        feature.batch = Some("original".into());
        let tracks = vec![song("a", "9"), feature.clone(), song("c", "4"), feature];
        let q = artist_queue("12", tracks, |_| true, || panic!("unexpected lookup")).unwrap();
        assert_eq!(q.iter().map(|t| &*t.id).collect::<Vec<_>>(), ["b", "a", "c"]);
        assert_eq!(q[0].batch.as_deref(), Some("original"));
    }

    #[test]
    fn unavailable_credit_uses_catalogue_or_keeps_previous_queue() {
        let radio = vec![song("a", "9"), song("bad", "12")];
        let q = artist_queue("12", radio.clone(), |t| t.id != "bad", || Ok(vec![song("b", "12")])).unwrap();
        assert_eq!(q[0].id, "b");
        assert!(artist_queue("12", radio, |t| t.id != "bad", || Ok(vec![song("a", "9")])).is_err());
    }
}
