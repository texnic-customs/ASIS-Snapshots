use super::*;
use crate::equalizer::{EqSettings, Shared};
use serde_json::{json, Value};

#[derive(Clone, Debug)]
pub enum Command {
    Select(usize), Rename(String), Save, Cancel, Compare, Reset, ResetAll, Recall(usize), Anchor(usize), Eq, Bypass, Enable,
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
        json!({"name":self.name,"delay":v.delay,"lcShift":v.shift[0],"rcShift":v.shift[1],"left":-(v.trim[0] as i16),"right":-(v.trim[1] as i16),
            "enabled":self.enabled,"anchors":self.anchors,"eq":self.eq.map(|e|json!({"enabled":e.enabled,"gains":e.gains,"preamp":e.preamp}))})
    }
    fn decode(data:&Value)->Option<Self>{
        let mut p=Self::new(0);
        let int=|v:&Value,min:i64,max:i64|v.as_i64().filter(|x|(min..=max).contains(x));
        p.name=data["name"].as_str()?.chars().take(24).collect();
        p.enabled=data["enabled"].as_bool()?;
        p.scene.delay=int(&data["delay"],-1000,1000)? as i16;
        // Pre-steering v3 profiles have neither key. Never accept a partial pair.
        if data.get("lcShift").is_some() || data.get("rcShift").is_some() {
            p.scene.shift=[int(&data["lcShift"],-100,100)? as i8,int(&data["rcShift"],-100,100)? as i8];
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
    user:Option<String>,output:Option<String>,epoch:u64,bank:Bank,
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
    fn key(&self)->Option<String>{Some(crate::library::checksum(self.output.as_deref()?.as_bytes()))}
    fn save(&mut self,bank:&Bank,all:bool)->Option<()>{
        let path=self.bank_file()?;
        let mut doc=if all {json!({"version":3,"reset":true,"outputs":{}})} else {self.doc.clone()?};
        doc["outputs"][self.key()?]=bank.encode();
        let temp=path.with_extension("tmp");
        std::fs::write(&temp,serde_json::to_vec(&doc).ok()?).ok()?;
        std::fs::rename(temp,path).ok()?;
        self.doc=Some(doc);
        Some(())
    }
}
#[derive(Default)]
pub struct SceneControl {
    pub(super) current:AtomicU64, pub(super) route:Mutex<Route>,pub(crate) eq:Shared,
}
impl SceneControl {
    pub fn get(&self)->Adjustment{Adjustment::unpack(self.current.load(Ordering::Acquire))}
    fn apply(&self,r:&Route) {
        let p=r.bank.edit();
        let enabled=!r.bank.comparing && p.enabled;
        self.current.store(if enabled{p.scene.packed()}else{0},Ordering::Release);
        let eq=if r.bank.comparing {EqSettings::default()} else if enabled {p.eq.unwrap_or(r.base_eq)} else {r.base_eq};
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
    pub fn output(&self,id:&str){
        let mut r=self.route.lock().unwrap();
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
        let mut b=r.bank.clone();
        let i=b.active;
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
}
