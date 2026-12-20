//! Offline notices remain accessible before authentication.
use crate::{ui, App, Message};
use iced::{Alignment, Element, Length, Padding, widget::{button,column,container,row,stack,text}};

pub(crate) const SCROLLER:&str="legal-notices";
pub(crate) const TITLE:&str="Правовая информация";
pub(crate) const CREDIT:&str="ASIS made by texnic customs";
pub(crate) const BYLINE:&str="made by texnic customs";
pub(crate) const PROJECT:&str="https://github.com/texnic-customs/ASIS";

pub(crate) fn project_footer()->Element<'static,Message> {
    let c=ui::c();
    let link=button(row![ui::icon(ui::LINK,15.,c.accent),
        text("GitHub ↗").font(ui::font_medium()).size(12).color(c.accent)]
        .spacing(5).align_y(Alignment::Center))
        .padding([5,12]).style(ui::secondary).on_press(Message::OpenLink(PROJECT));
    container(column![text(CREDIT).size(12).color(c.muted),link].align_x(Alignment::Center).spacing(6))
        .center_x(Length::Fill).padding([12,0]).into()
}

// Fade into the existing spacer only on a slow start, never extend the splash.
pub(crate) fn credit_alpha(elapsed:f32,closing:Option<f32>)->f32 {
    ((elapsed.min(closing.unwrap_or(elapsed))-0.8)/0.28).clamp(0.0,1.0)
}
const POLICY:&str=include_str!("../assets/asis-legal.txt");
const DOCUMENTS:[(&str,&str);4]=[
    ("GNU GPL v3",include_str!("../LICENSE")),
    ("Onest · SIL OFL",include_str!("../assets/fonts/Onest-OFL.txt")),
    ("Unbounded · SIL OFL",include_str!("../assets/fonts/Unbounded-OFL.txt")),
    ("Apache 2.0",include_str!("../assets/Apache-2.0.txt")),
];

impl App {
    pub fn legal_page(&self,page:usize)->Element<'_,Message>{
        let mut content=column![].spacing(12).width(Length::Fill);
        let document=page.checked_sub(1).and_then(|i|DOCUMENTS.get(i));
        let to=if document.is_some(){Some(0)}else{None};
        let close=button(text(if to.is_none(){"Закрыть"}else{"К разделу"})).style(ui::secondary)
            .padding([9,16]).on_press(Message::Legal(to));
        let head=row![text(document.map_or(TITLE,|d|d.0)).font(ui::font_headline())
            .size(25).width(Length::Fill),close].align_y(Alignment::Center);
        if let Some((_,body))=document {
            content=content.push(text(*body).size(15).color(ui::c().text));
        }else{
            content=content.push(text(format!("ASIS {}",env!("CARGO_PKG_VERSION"))).size(14).color(ui::c().accent));
            for line in POLICY.lines().filter(|s|!s.is_empty()){
                if let Some(heading)=line.strip_prefix("# ") {
                    content=content.push(text(heading).size(20).font(ui::font_medium()).color(ui::c().strong));
                }else if let Some((title,url))=line.strip_prefix('@').and_then(|l|l.split_once('|')) {
                    if url.starts_with("https://") {
                        content=content.push(button(text(format!("{title} ↗")).size(15)).padding([7,10])
                            .style(ui::secondary).on_press(Message::OpenLink(url)));
                    }
                }else{
                    content=content.push(text(line).size(16).color(ui::c().text));
                }
            }
            #[cfg(windows)]
            {content=content.push(text("Для Windows проверяйте цифровую подпись отдельно в свойствах файла. Отсутствие подписи означает, что Windows не подтверждает издателя.").size(14).color(ui::c().muted));}
            content=content.push(text("Лицензии без сети").font(ui::font_medium()).size(20));
            let mut links=row![].spacing(7);
            for (i,(name,_)) in DOCUMENTS.iter().enumerate(){
                links=links.push(button(text(*name)).padding([8,12]).style(ui::secondary).on_press(Message::Legal(Some(i+1))));
            }
            content=content.push(links.wrap().vertical_spacing(7));
        }
        let body=ui::scroll(container(content).padding(Padding::ZERO.right(20))).id(SCROLLER).height(Length::Fill);
        let card=container(column![head,body].spacing(20)).max_width(850).height(Length::Fill).padding(24);
        stack![container(card).padding(Padding::ZERO.top(crate::caption::HEIGHT)).center_x(Length::Fill).height(Length::Fill).style(ui::root),
            self.view_caption()].into()
    }
}

#[test]
fn public_legal_links_and_offline_licenses_are_present(){
    for body in [POLICY, include_str!("../CHANGES.md")] {
        let lower = body.to_lowercase();
        assert!(!lower.contains("asis-library") && !lower.contains("библиотека asis"));
    }
    assert_eq!(CREDIT, format!("ASIS {BYLINE}"));
    assert_eq!(CREDIT,"ASIS made by texnic customs");
    assert_eq!(PROJECT,"https://github.com/texnic-customs/ASIS");
    let links:Vec<_>=POLICY.lines().filter_map(|s|s.strip_prefix('@')?.split_once('|')).collect();
    assert!(links.contains(&(CREDIT,PROJECT)));
    for expected in [PROJECT, "https://yandex.ru/support/music/", "https://yandex.ru/legal/music_termsofuse/ru/",
        "https://github.com/texnic-customs/ASIS-Snapshots", "https://github.com/texnic-customs/ASIS/releases"] {
        assert_eq!(links.iter().filter(|(_,url)|*url==expected).count(),1,"{expected}");
    }
    assert_eq!(credit_alpha(0.57,None),0.);
    assert_eq!(credit_alpha(1.1,Some(0.6)),0.);
    assert!(credit_alpha(0.95,None)>0.);
    assert_eq!(credit_alpha(1.5,None),1.);
    assert!(POLICY.contains("https://github.com/texnic-customs/ASIS/releases"));
    for line in POLICY.lines().filter(|l|l.starts_with('@')){
        assert!(line.split_once('|').unwrap().1.starts_with("https://"));
    }
    assert!(DOCUMENTS.iter().all(|(_,body)|body.len()>3000));
}
