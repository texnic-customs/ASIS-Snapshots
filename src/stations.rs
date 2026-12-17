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
