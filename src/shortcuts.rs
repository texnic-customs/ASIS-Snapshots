//! Physical bindings are independent of the current text input language.
//! A slot is named by its factory binding, so adding a command never shifts others.
use crate::{Message, HOTKEYS, SEEK_STEP};
use iced::keyboard::{self, key::{Named, Physical}};
use std::{collections::{BTreeMap,HashSet},fs};

#[derive(Default)]
pub struct Keys {
    changes: BTreeMap<String,String>,
    pub editing: Option<&'static str>,
}

fn slots() -> impl Iterator<Item = &'static str> {
    HOTKEYS.iter().flat_map(|(_, rows)| rows.iter())
        .flat_map(|(_, options)|options.iter().copied())
        .filter(|s|command(s,false).is_some())
}

pub fn command(slot:&str, repeat:bool) -> Option<Message> {
    Some(match slot {
        "→"|"L" => Message::SeekBy(SEEK_STEP),
        "←"|"J" => Message::SeekBy(-SEEK_STEP),
        "↑" => Message::VolumeBy(1.0),
        "↓" => Message::VolumeBy(-1.0),
        _ if repeat => return None,
        "Пробел"|"K" => Message::Toggle,
        "N" => Message::Next,
        "P" => Message::Previous,
        "M" => Message::ToggleMute,
        "F" => Message::LikeCurrent,
        "D" => Message::DislikeCurrent,
        "R" => Message::RepeatNext,
        "S" => Message::ShuffleToggle,
        "W" => Message::FullToggle,
        "Ctrl+F" => Message::FocusSettingsSearch,
        _ => return None,
    })
}

pub fn chord(key:&keyboard::Key, physical:Physical, mods:keyboard::Modifiers) -> Option<String> {
    if mods.logo() { return None; }
    let base=match key {
        keyboard::Key::Named(Named::Space)=>"Пробел".to_owned(),
        keyboard::Key::Named(Named::ArrowUp)=>"↑".to_owned(),
        keyboard::Key::Named(Named::ArrowDown)=>"↓".to_owned(),
        keyboard::Key::Named(Named::ArrowLeft)=>"←".to_owned(),
        keyboard::Key::Named(Named::ArrowRight)=>"→".to_owned(),
        _=>{
            let Physical::Code(code)=physical else {return None};
            let name=format!("{code:?}");
            if let Some(c)=name.strip_prefix("Key").or_else(||name.strip_prefix("Digit")) {
                if c.len()!=1 {return None}
                c.to_owned()
            } else if name.strip_prefix('F').and_then(|n|n.parse::<u8>().ok()).is_some_and(|n|(1..=24).contains(&n)) {
                name
            } else {return None}
        }
    };
    if (mods.alt() && base=="F4") || (mods.control() && matches!(base.as_str(),"C"|"V"|"X"|"Z"|"A")) {
        return None;
    }
    let mut name=String::new();
    if mods.control() {name+="Ctrl+";}
    if mods.alt() {name+="Alt+";}
    if mods.shift() {name+="Shift+";}
    Some(name+&base)
}

impl Keys {
    pub fn load() -> Self {
        let path=crate::api::data_dir().join("hotkeys.json");
        let changes=fs::read(path).ok().and_then(|v|serde_json::from_slice(&v).ok()).unwrap_or_default();
        let keys=Self{ changes,editing:None };
        if keys.valid() { keys } else { Self::default() }
    }

    fn valid(&self) -> bool {
        let mut used=HashSet::new();
        self.changes.keys().all(|k|slots().any(|s|s==k))
            && slots().all(|s|{
                let key=self.label(s);
                !key.is_empty() && key.len()<=40 && !key.contains(char::is_control) && used.insert(key)
            })
    }

    pub fn label<'a>(&'a self,slot:&'a str) -> &'a str {
        self.changes.get(slot).map(String::as_str).unwrap_or(slot)
    }

    pub fn resolve(&self,name:&str,repeat:bool)->Option<Message> {
        command(slots().find(|s|self.label(s)==name)?,repeat)
    }

    fn assign(&mut self, slot:&str,name:String)->Result<(),String> {
        if let Some(other)=slots().find(|s|*s!=slot && self.label(s)==name) {
            let action=HOTKEYS.iter().flat_map(|(_,items)|items.iter())
                .find(|(_,keys)|keys.contains(&other)).unwrap().0;
            return Err(format!("{name} уже назначено на «{action}»"));
        }
        if name==slot { self.changes.remove(slot); } else { self.changes.insert(slot.to_owned(),name); }
        Ok(())
    }

    pub fn save(&mut self,change:Option<(&str,String)>)->Result<(),String> {
        let mut next=Self{changes:self.changes.clone(),editing:None};
        if let Some((slot,key))=change { next.assign(slot,key)?; }
        else { next.changes.clear(); }
        let dir=crate::api::data_dir();
        let temp=dir.join("hotkeys.json.tmp");
        let body=serde_json::to_vec(&next.changes).map_err(|e|e.to_string())?;
        fs::create_dir_all(&dir).and_then(|_|fs::write(&temp,body))
            .and_then(|_|fs::rename(temp,dir.join("hotkeys.json")))
            .map_err(|_|"Не удалось сохранить сочетания клавиш".to_string())?;
        *self=next;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn edit_updates_binding_and_label_without_stealing_other_commands() {
        let mut k=Keys::default();
        assert!(k.valid());
        assert!(k.assign("N","P".into()).is_err());
        assert!(matches!(k.resolve("N",false),Some(Message::Next)));
        k.assign("N","Ctrl+Shift+Q".into()).unwrap();
        assert!(k.resolve("N",false).is_none());
        assert!(matches!(k.resolve(k.label("N"),false),Some(Message::Next)));
        assert!(k.resolve(k.label("N"),true).is_none());
        assert!(matches!(k.resolve("→",true),Some(Message::SeekBy(_))));
        let saved=serde_json::to_vec(&k.changes).unwrap();
        let loaded=Keys{changes:serde_json::from_slice(&saved).unwrap(),editing:None};
        assert_eq!(loaded.label("N"),"Ctrl+Shift+Q");
    }
}
