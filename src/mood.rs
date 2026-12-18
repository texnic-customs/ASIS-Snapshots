use crate::{Message,ui};
use iced::{Point,Rectangle,Renderer,Theme,mouse,widget::canvas::{self,Action,Event,Geometry,Frame,Path}};

pub struct Pad(pub usize);
fn mood(x:f32,y:f32)->usize{
    if (x-0.5).abs()<=0.12 && (y-0.5).abs()<=0.12 {0}
    else if y<0.5 { if x<0.5 {1}else{2} }
    else if x<0.5 {4}else{3}
}
pub fn load()->String{
    std::fs::read_to_string(crate::api::config_dir().join("wave-genre.txt")).ok()
        .filter(|s|s.starts_with("genre:")&&s.len()<120&&!s.contains([',','\n','\r'])).unwrap_or_default()
}
pub fn save(seed:&str){
    let _=std::fs::write(crate::api::config_dir().join("wave-genre.txt"),seed);
}
impl canvas::Program<Message> for Pad{
    type State=Option<Point>;
    fn update(&self,state:&mut Self::State,event:&Event,bounds:Rectangle,cursor:mouse::Cursor)->Option<Action<Message>>{
        let at=cursor.position_in(bounds);
        match event {
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Left)) if at.is_some()=> *state=at,
            Event::Mouse(mouse::Event::CursorMoved{..}) if state.is_some()=> *state=at.or(*state),
            Event::Mouse(mouse::Event::ButtonReleased(mouse::Button::Left)) if state.is_some()=>{
                let p=state.take()?;
                return Some(Action::publish(Message::WaveTune(2,mood(p.x/bounds.width,p.y/bounds.height))).and_capture())
            }
            Event::Window(iced::window::Event::Unfocused)=>*state=None,
            _=>return None,
        }
        Some(Action::request_redraw().and_capture())
    }
    fn draw(&self,state:&Self::State,renderer:&Renderer,_:&Theme,bounds:Rectangle,_:mouse::Cursor)->Vec<Geometry>{
        let mut f=Frame::new(renderer,bounds.size());
        let c=ui::c();
        let at=|x:f32,y:f32|Point::new(18.+x*(bounds.width-36.),18.+y*(bounds.height-36.));
        for x in 0..5 {for y in 0..5 {
            f.fill(&Path::circle(at(x as f32/4.,y as f32/4.),1.8),c.muted.scale_alpha(0.55));
        }}
        let p=state.unwrap_or_else(||match self.0{1=>at(0.,0.),2=>at(1.,0.),3=>at(1.,1.),4=>at(0.,1.),_=>at(0.5,0.5)});
        f.fill(&Path::circle(p,18.),c.accent.scale_alpha(0.22));
        f.fill(&Path::circle(p,12.),c.text);
        f.fill(&Path::circle(p,10.),c.accent);
        vec![f.into_geometry()]
    }
}
#[test]
fn yandex_mood_anchors(){
    assert_eq!([mood(0.,0.),mood(1.,0.),mood(1.,1.),mood(0.,1.),mood(0.5,0.5)],[1,2,3,4,0]);
}
