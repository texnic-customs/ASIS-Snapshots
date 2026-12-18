use std::sync::OnceLock;
use crate::api::Track;

fn words(s:&str)->Vec<String> {
    s.to_lowercase().replace('ё',"е").split(|c:char|!c.is_alphanumeric())
        .filter(|w|!w.is_empty()).map(str::to_owned).collect()
}
fn near(a:&str,b:&str)->bool {
    if a.len()<5 || a.len().abs_diff(b.len())>4 || a.chars().chain(b.chars()).any(char::is_numeric) {return false;}
    let (a,b)=(a.chars().collect::<Vec<_>>(),b.chars().collect::<Vec<_>>());
    if a.len()<5 || a.len().abs_diff(b.len())>1{return false;}
    let n=a.iter().zip(&b).take_while(|(a,b)|a==b).count();
    if n==a.len().min(b.len()) {return true;}
    a[n+usize::from(a.len()>=b.len())..]==b[n+usize::from(b.len()>=a.len())..]
}

struct Entry {
    fields:Vec<&'static str>,
    title:Vec<String>,
    artist:Vec<String>,
}
fn entries()->&'static [Entry] {
    static DATA:OnceLock<Vec<Entry>>=OnceLock::new();
    DATA.get_or_init(||include_str!("../assets/catalog.tsv").lines().filter_map(|line|{
        let fields:Vec<_>=line.split('\t').collect();
        if fields.len()<4 || fields[0].parse::<u64>().is_err(){return None;}
        Some(Entry{title:words(fields[3]),artist:words(fields[2]),fields})
    }).collect())
}
fn score(q:&[String], title:&[String], artist:&[String])->Option<u8>{
    if q.is_empty(){return None;}
    if q==title {return Some(0);}
    if q.iter().eq(title.iter().chain(artist))||q.iter().eq(artist.iter().chain(title)){return Some(1);}
    let mut cost=2;
    for term in q {
        let mut pool=title.iter().chain(artist);
        if pool.clone().any(|w|w.starts_with(term)){continue;}
        if cost>2||!pool.any(|w|near(term,w)){return None;}
        cost=3;
    }
    Some(cost)
}
pub fn matches(query:&str,title:&str,artist:&str)->bool{
    score(&words(query),&words(title),&words(artist)).is_some()
}
pub fn merge(query:&str, tracks:&mut Vec<Track>, current:Option<&Track>) {
    let q=words(query);
    if q.iter().map(|word|word.chars().count()).sum::<usize>()<2{return;}
    if let Some(t)=current.filter(|t|score(&q,&words(&t.title),&words(&t.artists)).is_some()){
        if !tracks.iter().any(|hit| hit.id==t.id){tracks.push(t.clone());}
    }
    if crate::uncensor::enabled(){
        let mut hits:Vec<_>=entries().iter().filter_map(|e|{
            let rank=if query.trim()==e.fields[0]{0}else{score(&q,&e.title,&e.artist)?};
            Some((rank,e))
        }).collect();
        hits.sort_by_key(|(rank,_)|*rank);
        for (_,e) in hits.into_iter().take(100) {
            let f=&e.fields;
            if tracks.iter().any(|t|t.id==f[0]) || crate::uncensor::file(f[0]).is_none(){continue;}
            let mut artists=Vec::new();
            if f.len()>=7 {
                for a in f[5..].chunks_exact(2){ artists.push(serde_json::json!({"id":a[0],"name":a[1]})); }
            }
            if artists.is_empty(){artists.push(serde_json::json!({"name":f[2]}));}
            let mut meta=serde_json::json!({"id":f[0],"available":false,"artists":artists,"title":f[3],"durationMs":f[1].parse::<u64>().unwrap_or(0)});
            if let Some(uri)=f.get(4).and_then(|v|v.strip_prefix("https://avatars.yandex.net/")).filter(|u|u.starts_with("get-music-content/")){
                meta["coverUri"]=uri.into();
                if let Some(id)=uri.split(".a.").nth(1).and_then(|s|s.split('-').next()).and_then(|s|s.parse::<u64>().ok()){
                    meta["albums"]=serde_json::json!([{"id":id,"coverUri":uri}]);
                }
            }
            if let Some(hit)=crate::api::parse_track(&meta){tracks.push(hit);}
        }
    }
    tracks.sort_by_cached_key(|t|score(&q,&words(&t.title),&words(&t.artists)).unwrap_or(4));
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn finds_slava_before_opening_album(){
        let e=entries().iter().find(|e|e.fields[0]=="117219738").unwrap();
        for (query,rank) in [("кайфоград",0),("Кайфоград Слава КПСС",1),("слава кпсс кайфоград",1),("кайфог",2),("кафоград",3)] {
            assert_eq!(score(&words(query),&e.title,&e.artist),Some(rank));
        }
        assert!(!near("кафоград2","кайфоград"));
        assert!(!matches("кайфоград 2","Кайфоград","Слава КПСС"));
        assert!(!matches("","Кайфоград","Слава КПСС"));
    }
}
