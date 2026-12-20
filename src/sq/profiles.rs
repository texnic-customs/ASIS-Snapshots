use super::*;
use crate::equalizer::{EqSettings, Shared};
use serde_json::{json, Value};

#[derive(Clone, Debug)]
pub enum Command {
    Select(usize), Rename(String), Save, Cancel, Compare, Reset, ResetAll, Recall(usize), Anchor(usize), Eq, Bypass, Enable,
    BindOutput(Option<String>), Balance(i16, bool), StoreBalance,
}
#[derive(Clone, Debug, PartialEq)]
pub struct Profile {
    pub name:String, pub scene:Adjustment, pub enabled:bool, pub anchors:[i16;5], pub eq:Option<EqSettings>,
}
impl Profile {
    fn new(index:usize)->Self{
        Self{name:["Вся сцена","Водитель","Пассажир"][index].into(),scene:Default::default(),enabled:true,
             anchors:[1000,500,0,-500,-1000],eq:None}
    }
    pub fn anchor_range(&self, i:usize) -> Option<std::ops::RangeInclusive<i16>> {
        if i >= self.anchors.len() || i == 2 { return None }
        let lower = if i == 4 { -1000 } else { self.anchors[i+1] + 1 };
        let upper = if i == 0 { 1000 } else { self.anchors[i-1] - 1 };
        Some(lower..=upper)
    }
    fn encode(&self)->Value {
        let v=self.scene;
        let mut out=json!({"name":self.name,"balance":v.balance(),"delay":v.delay,"left":-(v.trim[0] as i16),"right":-(v.trim[1] as i16),
            "enabled":self.enabled,"anchors":self.anchors,"eq":self.eq.map(|e|json!({"enabled":e.enabled,"gains":e.gains,"preamp":e.preamp}))});
        for (i,key) in ["lcShift","rcShift"].iter().enumerate() {
            let base=v.shift[i].clamp(-100,100);
            out[*key]=json!(base);
            if base!=v.shift[i] { out[format!("{key}Wide")]=json!(v.shift[i]); }
        }
        out
    }
    fn decode(data:&Value)->Option<Self>{
        let mut p=Self::new(0);
        let int=|v:&Value,min:i64,max:i64|v.as_i64().filter(|x|(min..=max).contains(x));
        p.name=data["name"].as_str()?.chars().take(24).collect();
        p.enabled=data["enabled"].as_bool()?;
        p.scene.delay=int(&data["delay"],-1000,1000)? as i16;
        if let Some(balance) = data.get("balance") {
            p.scene = p.scene.with_balance(int(balance,-100,100)? as i16);
        }
        // Pre-steering v3 profiles have neither key. Never accept a partial pair.
        if ["lcShift","rcShift","lcShiftWide","rcShiftWide"].iter().any(|k| data.get(*k).is_some()) {
            let max=Adjustment::MAX_SHIFT as i64;
            for (i,key) in ["lcShift","rcShift"].iter().enumerate() {
                let base=int(&data[*key],-100,100)?;
                let n=if let Some(value)=data.get(format!("{key}Wide")) {
                    let wide=int(value,-max,max)?;
                    if wide==base || wide.clamp(-100,100)!=base {return None}
                    wide
                } else {base};
                p.scene.shift[i]=n as i16;
            }
        }
        p.scene.trim=[(-int(&data["left"],-120,0)?) as u8,(-int(&data["right"],-120,0)?) as u8];
        for i in 0..5{p.anchors[i]=int(&data["anchors"][i],-1000,1000)? as i16;}
        if p.anchors[2]!=0 || p.anchors.windows(2).any(|s|s[0]<=s[1]){return None}
        let eq=&data["eq"];
        if !eq.is_null(){
            let mut bands=[0.;10];
            for i in 0..10{bands[i]=eq["gains"][i].as_f64().filter(|v|(-12.0..=12.0).contains(v))? as f32;}
            p.eq=Some(EqSettings{enabled:eq["enabled"].as_bool()?,preset:0,gains:bands,
                preamp:eq["preamp"].as_f64().filter(|v|(0.5..=1.5).contains(v))? as f32});
        }
        Some(p)
    }
}
#[derive(Clone)]
pub struct Bank {
    pub active:usize, pub slots:[Profile;3],pub drafts:[Profile;3], pub comparing:bool, pub legacy:bool,
    pub editing: Option<usize>, // Only while tuning this output. Never persisted.
}
impl Default for Bank{
    fn default()->Self{
        let slots=std::array::from_fn(Profile::new);
        Self{active:0, drafts:slots.clone(), slots, comparing:false, legacy:false, editing:None}
    }
}
impl Bank {
    pub fn edit(&self)->&Profile{&self.drafts[self.active]}
    pub fn dirty(&self)->bool{self.edit()!=&self.slots[self.active]}
    fn decode(data:&Value)->Option<Self>{
        let mut b=Self::default();
        b.active=data["active"].as_u64().filter(|v|*v<3)? as usize;
        for i in 0..3{b.slots[i]=Profile::decode(&data["slots"][i])?;}
        b.drafts=b.slots.clone();
        Some(b)
    }
    fn encode(&self)->Value{json!({"active":self.active,"slots":self.slots.each_ref().map(Profile::encode)})}
}
#[derive(Default)]
pub(super) struct Route {
    user:Option<String>,output:Option<String>,label:String,epoch:u64,bank:Bank,
    // Legacy files hash account + device together, and cannot be enumerated by account.
    // The per-user reset barrier also covers devices that are not currently connected.
    doc:Option<Value>,base_eq:EqSettings,
    #[cfg(test)]
    pub(super) test_root:Option<std::path::PathBuf>,
}
impl Route {
    fn file(&self) -> Option<std::path::PathBuf> {
        let uid = self.user.as_deref()?;
        let id = self.output.as_deref()?;
        let hash = crate::library::checksum(format!("sq1\0{uid}\0{id}").as_bytes());
        #[cfg(test)]
        if let Some(root) = &self.test_root {
            return Some(root.join(format!("sq-{hash}.bin")));
        }
        Some(crate::api::data_dir().join(format!("sq-{hash}.bin")))
    }
}

impl Route {
    pub(super) fn bank_file(&self)->Option<std::path::PathBuf>{
        let hash=crate::library::checksum(self.user.as_deref()?.as_bytes());
        Some(self.file()?.with_file_name(format!("sq3-{hash}.json")))
    }
    fn physical(&self)->Option<String>{Some(crate::library::checksum(self.output.as_deref()?.as_bytes()))}
    fn key(&self)->Option<String>{
        let physical=self.physical()?;
        // A binding always names a bank directly, never another binding.
        if let Some(doc)=&self.doc {
            if let Some(k)=doc["bindings"][&physical].as_str().filter(|k|doc["outputs"][*k].is_object()){
                return Some(k.to_owned())
            }
        }
        Some(physical)
    }
    fn label(&self)->String{
        if self.label.trim().is_empty(){"Текущий выход".to_owned()}else{self.label.clone()}
    }
    fn banks(&self) -> Vec<(String,String)> {
        let mut banks=Vec::new();
        let physical=self.physical();
        if let Some(saved)=self.doc.as_ref().and_then(|d|d["outputs"].as_object()) {
            for (i,(k,b)) in saved.iter().enumerate(){
                let name=if Some(k)==physical.as_ref(){self.label()}else{
                    let label=b["label"].as_str().filter(|s|!s.trim().is_empty())
                        .or_else(||b["slots"][0]["name"].as_str()).unwrap_or("Без названия");
                    format!("№{} · {}",i+1,clean_label(label))
                };
                banks.push((k.clone(),name));
            }
        }
        banks
    }
    fn bind_output(&mut self, bank:Option<String>)->Option<()> {
        if self.bank.drafts!=self.bank.slots{return None}
        let physical=self.physical()?;
        let mut doc=self.doc.clone()?;
        if doc["bindings"].is_null(){doc["bindings"]=json!({});}
        match bank {
            Some(k) if k!=physical && Bank::decode(&doc["outputs"][&k]).is_some()=>{
                doc["bindings"].as_object_mut()?.insert(physical,json!(k));
            },
            None=>{doc["bindings"].as_object_mut()?.remove(&physical);},
            _=>return None,
        }
        self.write(doc)
    }
    fn save(&mut self,bank:&Bank,all:bool)->Option<()>{
        let mut doc=if all {json!({"version":3,"reset":true,"outputs":{}})} else {self.doc.clone()?};
        let physical=self.physical()?;
        let key=if all {physical.clone()} else {self.key()?};
        let label=if key==physical{self.label.clone()}else{doc["outputs"][&key]["label"].as_str().unwrap_or("").to_owned()};
        doc["outputs"][&key]=bank.encode();
        if !label.is_empty(){doc["outputs"][&key]["label"]=json!(label);}
        self.write(doc)
    }
    fn write(&mut self,doc:Value)->Option<()> {
        let path=self.bank_file()?;
        let temp=path.with_extension("tmp");
        std::fs::write(&temp,serde_json::to_vec(&doc).ok()?).ok()?;
        std::fs::rename(temp,path).ok()?;
        self.doc=Some(doc);
        Some(())
    }
}
fn clean_label(s:&str)->String{s.chars().filter(|c|!c.is_control()).take(48).collect()}
#[derive(Default)]
pub struct SceneControl {
    pub(super) current:AtomicU64, pub(super) route:Mutex<Route>,pub(crate) eq:Shared,
    eq_override:std::sync::atomic::AtomicBool,
}
impl SceneControl {
    pub fn get(&self)->Adjustment{Adjustment::unpack(self.current.load(Ordering::Acquire))}
    pub fn has_correction(&self)->bool {
        self.get()!=Adjustment::default() || self.eq_override.load(Ordering::Acquire)
    }
    pub fn output_label(&self)->String{self.route.lock().unwrap().label()}
    pub fn reset_description(&self)->String{
        let r=self.route.lock().unwrap();
        let mut names:Vec<_>=r.banks().into_iter().map(|(_,n)|n).collect();
        if !names.contains(&r.label()){names.insert(0,r.label());}
        names.join(", ")
    }
    pub fn bindings(&self)->(Option<String>,Vec<(String,String)>){
        let r=self.route.lock().unwrap();
        let physical=r.physical();
        let bound=r.key().filter(|k|Some(k)!=physical.as_ref());
        let mut banks=r.banks();
        banks.retain(|(k,_)|Some(k)!=physical.as_ref());
        (bound,banks)
    }
    pub fn eq_label(&self)->String{
        let r=self.route.lock().unwrap();
        if r.bank.comparing{return "Сравнение · эквалайзер ASIS отключён".into()}
        let p=r.bank.edit();
        let (source,eq)=match p.eq {
            Some(e) if p.enabled=>("Эквалайзер профиля SQ",e),
            _=>("Общий эквалайзер ASIS",r.base_eq),
        };
        let state=if !eq.enabled {"выключен"}else if eq.is_flat() {"без поправок"}else{"включён"};
        format!("{source} · {state}")
    }
    fn apply(&self,r:&Route) {
        let p=r.bank.edit();
        let enabled=!r.bank.comparing && p.enabled;
        self.current.store(if enabled{p.scene.packed()}else{0},Ordering::Release);
        let eq=if r.bank.comparing {EqSettings::default()} else if enabled {p.eq.unwrap_or(r.base_eq)} else {r.base_eq};
        self.eq_override.store(enabled && p.eq.is_some() && (!eq.is_flat() || !r.base_eq.is_flat()),Ordering::Release);
        self.eq.set(eq);
    }
    pub fn base_eq(&self,eq:EqSettings){
        let mut r=self.route.lock().unwrap();
        r.base_eq=eq;
        self.apply(&r);
    }
    fn load(&self,r:&mut Route){
        r.epoch=r.epoch.wrapping_add(1);
        r.bank=Bank::default();
        r.doc=r.bank_file().and_then(|path|{
            match std::fs::read(path) {
                Ok(data)=>serde_json::from_slice::<Value>(&data).ok().filter(|d|d["version"]==3 && d["outputs"].is_object()),
                Err(e) if e.kind()==std::io::ErrorKind::NotFound=>Some(json!({"version":3,"outputs":{}})),
                _=>None,
            }
        });
        if let (Some(doc),Some(k))=(&r.doc,r.key()){
            let data=&doc["outputs"][&k];
            if !data.is_null(){
                if let Some(bank)=Bank::decode(data){r.bank=bank}else{r.doc=None;}
            } else if doc["reset"]!=true {
                if let Some(old)=r.file().and_then(|f|Adjustment::from_record(&std::fs::read(f).ok()?)){
                    r.bank.legacy=old.position>0;
                    r.bank.slots[0].scene=Adjustment{position:0,..old};
                    r.bank.drafts=r.bank.slots.clone();
                    // Leave the original binary untouched as the rollback copy.
                    let _=r.save(&r.bank.clone(),false);
                }
            }
        }
        self.apply(r);
    }
    pub fn bind(&self,user:Option<&str>){
        let mut r=self.route.lock().unwrap();
        if r.user.as_deref()!=user{r.user=user.map(str::to_owned);self.load(&mut r)}
    }
    #[cfg(test)]
    pub fn output(&self,id:&str){self.output_named(id,"")}
    pub fn output_named(&self,id:&str,label:&str){
        let mut r=self.route.lock().unwrap();
        r.label=clean_label(label);
        if r.output.as_deref()!=Some(id){r.output=Some(id.into());self.load(&mut r)}
    }
    pub fn stop_editing(&self) {
        let mut r = self.route.lock().unwrap();
        r.bank.editing = None;
        r.bank.comparing = false;
        r.epoch = r.epoch.wrapping_add(1);
        self.apply(&r);
    }
    pub fn status(&self)->(u64,Adjustment,Adjustment){
        let r=self.route.lock().unwrap();
        (r.epoch,r.bank.edit().scene,r.bank.slots[r.bank.active].scene)
    }
    pub fn snapshot(&self)->(u64,Bank){
        let r=self.route.lock().unwrap();(r.epoch,r.bank.clone())
    }
    pub fn adjust(&self,epoch:u64,next:Adjustment,save:bool)->bool{
        let mut r=self.route.lock().unwrap();
        if epoch!=r.epoch || r.user.is_none() || next!=Adjustment::unpack(next.packed()){return false}
        let mut bank=r.bank.clone();
        bank.comparing=false;
        bank.drafts[bank.active].scene=next;
        bank.drafts[bank.active].enabled=true;
        if save{
            bank.editing=None;
            bank.slots[bank.active]=bank.edit().clone();
            if r.save(&bank,false).is_none(){return false}
        }
        r.bank=bank;
        self.apply(&r);
        true
    }
    pub fn command(&self,epoch:u64,cmd:Command)->bool{
        let mut r=self.route.lock().unwrap();
        if epoch!=r.epoch || r.user.is_none() || r.output.is_none(){return false}
        if let Command::BindOutput(bank)=cmd {
            if r.bind_output(bank).is_none(){return false}
            self.load(&mut r);
            return true
        }
        let mut b=r.bank.clone();
        let i=b.active;
        if matches!(cmd, Command::Balance(..) | Command::StoreBalance) {
            if b.comparing || !b.edit().enabled || !b.slots[i].enabled { return false; }
            let (value,commit) = match cmd {
                Command::Balance(n,commit) if (-100..=100).contains(&n) => (n,commit),
                Command::StoreBalance => (b.edit().scene.balance(),true),
                _ => return false,
            };
            b.drafts[i].scene = b.edit().scene.with_balance(value);
            if commit {
                b.slots[i].scene = b.slots[i].scene.with_balance(value);
                if r.save(&b,false).is_none() {
                    r.bank.drafts[i].scene.position = r.bank.slots[i].scene.position;
                    self.apply(&r);
                    return false
                }
                r.epoch = r.epoch.wrapping_add(1);
            }
            r.bank=b;
            self.apply(&r);
            return true
        }
        let p=&mut b.drafts[i];
        let mut save=false;
        let mut reset=false;
        if !matches!(cmd,Command::Compare){b.comparing=false}
        if matches!(cmd, Command::Select(_) | Command::Compare | Command::Enable | Command::Cancel |
            Command::Reset | Command::ResetAll | Command::Save) {
            b.editing = None;
        }
        match cmd {
            Command::Select(n) if n<3=>{b.active=n;save=true;},
            Command::Rename(n)=>p.name=n.chars().filter(|c|!c.is_control()).take(24).collect(),
            Command::Save=>{if p.name.trim().is_empty(){return false}b.slots[i]=p.clone();save=true;},
            Command::Compare=>b.comparing=!b.comparing,
            Command::Enable=>p.enabled=!p.enabled,
            Command::Cancel=>*p=b.slots[i].clone(),
            Command::Reset=>{*p=Profile::new(i);b.slots[i]=p.clone();save=true;},
            Command::ResetAll=>{b=Bank::default();reset=true;save=true;},
            Command::Eq=>p.eq=Some(EqSettings{preset:0,..r.base_eq}),
            Command::Bypass=>p.eq=None,
            Command::Recall(j) if j<p.anchors.len() => {
                b.editing = (j != 2).then_some(j);
                p.scene.delay = p.anchors[j];
                p.enabled = true;
            },
            Command::Anchor(j) if b.editing == Some(j) => {
                if p.name.trim().is_empty() || !p.anchor_range(j).is_some_and(|range| range.contains(&p.scene.delay)) {
                    return false
                }
                p.anchors[j] = p.scene.delay;
                b.slots[i] = p.clone();
                b.editing = None;
                save = true;
            },
            _=>return false,
        }
        if save && r.save(&b,reset).is_none(){return false}
        if save{r.epoch=r.epoch.wrapping_add(1)}
        r.bank=b;self.apply(&r);true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn images_default_off_and_save_independently(){
        let mut p=Profile::new(1);
        let mut old=p.encode();
        for key in ["lcShift","rcShift"] {old.as_object_mut().unwrap().remove(key);}
        assert_eq!(Profile::decode(&old),Some(p.clone()));
        p.scene.shift=[-300,249];
        let mut wide=p.encode();
        assert_eq!(Profile::decode(&wide),Some(p.clone()));
        assert_eq!(wide["lcShift"],json!(-100));
        wide["lcShiftWide"]=json!(-301);
        assert!(Profile::decode(&wide).is_none());
        p.scene.shift=[-17,32];
        let mut pair=p.encode();
        assert_eq!(Profile::decode(&pair),Some(p));
        pair["lcShift"]=json!(101);
        assert!(Profile::decode(&pair).is_none());
        pair.as_object_mut().unwrap().remove("lcShift");
        assert!(Profile::decode(&pair).is_none());
    }
    #[test] fn anchor_ranges_follow_the_actual_neighbours() {
        let mut p = Profile::new(0);
        p.anchors = [801, 406, 0, -297, -955];
        assert_eq!(p.anchor_range(0), Some(407..=1000));
        assert_eq!(p.anchor_range(1), Some(1..=800));
        assert_eq!(p.anchor_range(2), None);
        assert_eq!(p.anchor_range(3), Some(-954..=-1));
        assert_eq!(p.anchor_range(4), Some(-1000..=-298));
        assert_eq!(p.anchor_range(5), None);
    }
    #[test] fn stereo_balance_isolated_and_persistent() {
        let root=std::env::temp_dir().join(format!("asis-level-{}-{}",std::process::id(),crate::random_seed()));
        std::fs::create_dir(&root).unwrap();
        let c=Control::default();c.route.lock().unwrap().test_root=Some(root.clone());
        c.bind(Some("user-a"));c.output("car");
        let run=|cmd|c.command(c.snapshot().0,cmd);
        let before=Adjustment{delay:12,trim:[2,4],shift:[5,-7],..Default::default()};
        assert!(c.adjust(c.snapshot().0,before,false));
        assert!(run(Command::Balance(-43,false)));
        assert!(run(Command::StoreBalance));
        assert_eq!(c.get(),before.with_balance(-43));
        assert!(run(Command::Select(1)));
        assert_eq!(c.get(),Adjustment::default());
        assert!(run(Command::Select(0)));
        c.output("buds");
        assert_eq!(c.get(),Adjustment::default());
        c.output("car");
        assert_eq!(c.get(),Adjustment::default().with_balance(-43));
        assert!(!run(Command::Balance(101,true)));
        for n in 0i16..=100 {
            let [l,a,b,r]=matrix(before.with_balance(-n).position);
            assert_eq!([l,a,b],[1.,0.,0.]);
            assert!((0.0..=1.0).contains(&r));
            assert_eq!(matrix(before.with_balance(n).position),[r,0.,0.,1.]);
        }
        assert!(run(Command::Balance(0,true)));
        assert!(!c.has_correction());
        std::fs::remove_dir_all(&root).unwrap();
    }
    #[test] fn draft_switch_save_isolation_and_reset_barrier(){
        let root=std::env::temp_dir().join(format!("asis-sq3-{}-{}",std::process::id(),crate::random_seed()));
        std::fs::create_dir(&root).unwrap();
        let create=||{
            let c=Control::default();c.route.lock().unwrap().test_root=Some(root.clone());
            c.bind(Some("user-a"));c.output("headphones");c
        };
        let c=create();
        let old=c.route.lock().unwrap().file().unwrap();
        std::fs::write(&old,Adjustment{position:501,delay:3,trim:[2,6],shift:[0,0]}.record()).unwrap();
        let c=create();
        assert_eq!(c.get(),Adjustment{position:0,delay:3,trim:[2,6],shift:[0,0]});
        let action=|cmd|c.command(c.status().0,cmd);
        assert!(action(Command::Rename("Студия".into())));
        assert!(action(Command::Select(2)));
        assert_eq!(create().snapshot().1.slots[0].name,"Вся сцена");
        assert!(action(Command::Select(0)));
        assert_eq!(c.snapshot().1.edit().name,"Студия");
        assert!(!action(Command::Anchor(1)));
        assert!(action(Command::Recall(1)));
        assert_eq!(c.get().delay, 500);
        let move_scene=|delay| c.adjust(c.status().0, Adjustment { delay, ..c.get() }, false);
        assert!(move_scene(0));
        assert!(!action(Command::Anchor(1)));
        assert_eq!(create().snapshot().1.edit().anchors[1], 500);
        assert!(move_scene(499));
        assert!(!action(Command::Anchor(3)));
        assert!(action(Command::Anchor(1)));
        assert_eq!(create().snapshot().1.edit().anchors, [1000,499,0,-500,-1000]);
        assert_eq!(c.snapshot().1.editing, None);
        assert!(action(Command::Recall(1)));
        assert_eq!(c.get().delay, 499);
        assert!(move_scene(65));
        assert!(action(Command::Save));
        assert_eq!(c.snapshot().1.editing, None);
        assert_eq!(create().get().delay, 65);
        assert_eq!(create().snapshot().1.edit().anchors[1], 499);
        for cmd in [Command::Recall(2), Command::Cancel, Command::Select(2)] {
            assert!(action(Command::Recall(1)));
            assert!(action(cmd));
            assert_eq!(c.snapshot().1.editing, None);
        }
        assert!(action(Command::Select(0)));
        assert_eq!(create().snapshot().1.edit().name,"Студия");
        assert!(action(Command::Compare));
        assert_eq!(c.get(),Adjustment::default());
        assert!(action(Command::Recall(3)));
        assert_eq!(c.snapshot().1.editing, Some(3));
        c.output("speaker");
        assert!(c.snapshot().1.editing.is_none());
        assert!(!c.snapshot().1.comparing);
        assert!(action(Command::ResetAll));
        assert_eq!(create().get(),Adjustment::default());
        std::fs::remove_file(old).unwrap();
        std::fs::remove_file(c.route.lock().unwrap().bank_file().unwrap()).unwrap();
        std::fs::remove_dir(root).unwrap();
    }

    #[test] fn profile_eq_and_bound_output_survive_restart_and_reset_together(){
        let root=std::env::temp_dir().join(format!("asis-binding-{}-{}",std::process::id(),crate::random_seed()));
        std::fs::create_dir(&root).unwrap();
        let create=||{
            let c=Control::default();c.route.lock().unwrap().test_root=Some(root.clone());
            c.bind(Some("user-a"));c.output_named("old-id","Наушники");c
        };
        let c=create();
        let action=|cmd|c.command(c.status().0,cmd);
        c.base_eq(EqSettings{enabled:true,preamp:0.9,..Default::default()});
        assert!(!c.has_correction());
        assert!(action(Command::Eq));
        assert!(action(Command::Save));
        assert!(c.has_correction());
        assert!(c.eq_label().contains("профиля"));
        c.output_named("new-id","Гарнитура");
        assert!(!c.has_correction());
        let old=c.bindings().1[0].0.clone();
        assert!(!action(Command::BindOutput(Some("unknown".to_owned()))));
        assert!(action(Command::Rename("Черновик".into())));
        assert!(!action(Command::BindOutput(Some(old.clone()))));
        assert!(action(Command::Cancel));
        assert!(action(Command::BindOutput(Some(old.clone()))));
        assert!(c.has_correction());
        let loaded=create();
        loaded.output_named("new-id","Гарнитура");
        assert!(loaded.has_correction());
        assert_eq!(loaded.bindings().0,Some(old));
        let reset=loaded.reset_description();
        assert!(reset.contains("Наушники") && reset.contains("Гарнитура") && !reset.contains("old-id"));
        assert!(action(Command::Compare));
        assert!(!c.has_correction());
        assert!(action(Command::ResetAll));
        assert!(c.bindings().0.is_none());
        assert!(!create().has_correction());
        assert_eq!(c.get(),Adjustment::default());
        std::fs::remove_file(c.route.lock().unwrap().bank_file().unwrap()).unwrap();
        std::fs::remove_dir(root).unwrap();
    }
}
