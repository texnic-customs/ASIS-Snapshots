//! Каталог станций. Идентификаторы получаем от сервиса, подписи используются только для поиска.
use crate::{lyrics::norm, settings};
use serde_json::Value;

pub const GROUPS: [&str; 7] = ["Все","Для вас","По занятиям","Жанры","Настроение","Эпохи","По странам"];
#[derive(Debug,Clone)]
pub struct Station {
    pub seed: String,
    pub name: String,
    pub group: usize,
    pub search: String,
}

pub fn catalogue(value: &Value) -> Vec<Station> {
    let mut list=Vec::new();
    let mut seen=std::collections::HashSet::<String>::new();
    let mut add=|kind:&str, tag:&str, name:&str| {
        let group = match kind {"activity"=>2,"genre"=>3,"mood"=>4,"epoch"=>5,"local"=>6,_=>return};
        let seed=format!("{kind}:{tag}");
        if name.trim().is_empty() || tag.is_empty() || !seen.insert(seed.clone()) { return; }
        let aliases=match seed.as_str() {
            "activity:road-trip"=>"за рулём еду в машине в пути автомобиль дорога поездка",
            "activity:work-background"=>"работа работаю учёба учусь фокус концентрация",
            "activity:workout"=>"спорт тренировка тренируюсь бегаю бег фитнес зал занимаюсь",
            "activity:fall-asleep"=>"отдыхаю сон ночь расслабиться",
            "activity:wake-up"=>"утро просыпаюсь будильник",
            "genre:rap"|"genre:hiphop"=>"хип хоп рэп",
            _=>"",
        };
        let search=norm(&format!("{name} {tag} {aliases}"));
        list.push(Station {seed,name:name.trim().into(),group,search});
    };
    for entry in value.as_array().into_iter().flatten() {
        let st=entry.get("station").unwrap_or(entry);
        let id=&st["id"];
        if let (Some(kind),Some(tag),Some(name))=(id["type"].as_str(),id["tag"].as_str(),st["name"].as_str()) {
            add(kind,tag,name);
        }
    }
    for (name,seed) in settings::WAVE_GROUPS[settings::ACTIVITY].1 {
        if let Some(tag)=seed.strip_prefix("activity:") {add("activity",tag,name)}
    }
    list.sort_by_cached_key(|s|(s.group,s.name.to_lowercase()));
    list
}

#[test]
fn station_filter_with_synonyms_and_unique_ids() {
    let all=catalogue(&serde_json::json!([
        {"station":{"id":{"type":"activity","tag":"road-trip"},"name":"За рулём"}},
        {"id":{"type":"genre","tag":"rock"},"name":"Рок"},
        {"station":{"id":{"type":"user","tag":"xxx"},"name":"Личное"}}
    ]));
    assert_eq!(all.iter().filter(|s|s.seed=="activity:road-trip").count(),1);
    assert_eq!(all.iter().find(|s|s.search.contains(&norm("Еду в машине"))).unwrap().name,"За рулём");
    assert_eq!(all.iter().find(|s|s.search.contains("учусь")).unwrap().seed,"activity:work-background");
    assert_eq!(all.iter().filter(|s|s.group==3).count(),1);
    assert!(all.iter().all(|s|s.group==2||s.group==3));
}

// Only compact the genre picker, never the full station catalogue.
pub const GENRE_PREVIEW:usize = 6;
pub const GENRE_LIMIT:usize = GENRE_PREVIEW + 12;
fn rank_genre(s:&Station) -> usize {
    const GROUPS: [&[&str];18]=[
        &["поп", "pop", "попмузыка"],
        &["рок", "rock"],
        &["хипхоп", "hiphop", "хипхопирэп", "hiphoprap"],
        &["рэп", "rap"],
        &["электроника", "electronic", "electronics", "электроннаямузыка"],
        &["метал", "металл", "metal"],
        &["танцевальная", "танцевальнаямузыка", "dance"],
        &["русскийрок", "rusrock", "russianrock"],
        &["инди", "indie"],
        &["альтернатива", "alternative"],
        &["фонк", "phonk"],
        &["rnb", "rb", "рнб"],
        &["шансон", "chanson"],
        &["классика", "classical", "classic", "классическаямузыка"],
        &["джаз", "jazz"],
        &["панк", "punk"],
        &["блюз", "blues"],
        &["регги", "reggae"],
    ];
    let key=|text:&str| text.to_lowercase().chars().filter(|c|c.is_alphanumeric()).collect::<String>();
    let name=key(&s.name);
    let id=key(s.seed.trim_start_matches("genre:"));
    let rank=|key:&str|GROUPS.iter().position(|group|group.contains(&key));
    rank(&name).or_else(||rank(&id)).unwrap_or(GROUPS.len())
}
pub fn filter_genres<'a>(all:&'a [Station],selected:&str,expanded:bool)->Vec<&'a Station>{
    let mut list=all.iter().filter(|s|s.group==3).collect::<Vec<_>>();
    list.sort_by_cached_key(|s|rank_genre(s));
    let limit=if expanded{GENRE_LIMIT}else{GENRE_PREVIEW};
    if let Some(i)=list.iter().position(|s|s.seed==selected).filter(|&i|i>=limit) {
        let pinned=list.remove(i);
        list.insert(limit-1,pinned);
    }
    list.truncate(limit);
    list
}
#[test]
fn genre_picker_is_bounded_and_keeps_a_selected_tail(){
    let row=|id:&str|Station{group:3,seed:format!("genre:{id}"),name:id.into(),search:String::new()};
    let mut all=(0..70).map(|i|row(&format!("other{i}"))).collect::<Vec<_>>();
    all.extend(["rap","hip-hop","rock","pop","metal","electronic"].map(row));
    for (expanded,len) in [(false,6),(true,18)]{
        let shown=filter_genres(&all,"genre:other65",expanded);
        assert_eq!(shown.len(),len);
        assert_eq!(shown.last().unwrap().seed,"genre:other65");
        assert_eq!(shown.iter().take(4).map(|s|s.name.as_str()).collect::<Vec<_>>(),["pop","rock","hip-hop","rap"]);
    }
    assert_eq!(all.len(),76);
    assert_eq!(filter_genres(&all[..2],"",false).len(),2);
}
