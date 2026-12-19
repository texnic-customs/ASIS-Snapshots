// State and player always keep linear amplitude. Only the UI changes scale.
pub fn gain(p:f32)->f32 {if p.is_finite(){p.clamp(0.,1.).powi(3)} else {0.}}
pub fn position(v:f32)->f32 {if v.is_finite(){v.clamp(0.,1.).cbrt()}else{0.}}
pub fn label(p:f32)->String{
    if !p.is_finite() || p<=0. {return "0 %".into()}
    if p<0.001{return "< 0,1 %".into()}
    format!("{:.1} %",p.min(1.)*100.).replace('.',",")
}
// Move towards the next grid line, with ten times finer steps below 10%.
pub fn step(p:f32,percent:u8,up:bool)->f32{
    let n=if p.is_finite(){p.clamp(0.,1.)*1000.}else{0.};
    let n=if (n-n.round()).abs()<0.0002 {n.round()}else{n};
    let quiet=n<100. || (n==100. && !up);
    let grid=percent.clamp(1,100) as f32 * if quiet {1.}else{10.};
    let next=if up {((n/grid).floor()+1.)*grid}else{((n/grid).ceil()-1.)*grid};
    if quiet {next.clamp(0.,100.)/1000.}else{next.clamp(100.,1000.)/1000.}
}
#[test]
fn quiet_steps_do_not_lose_small_movements() {
    assert_eq!(label(0.),"0 %");
    assert_eq!(label(0.0001),"< 0,1 %");
    assert_eq!(label(position(gain(0.005))),"0,5 %");
    assert_eq!(step(0.,5,true),0.005);
    assert_eq!(step(0.1,5,false),0.095);
    assert_eq!(step(0.26,5,true),0.30);
    for delta in [1,3,5,10,20] {
        for n in 1..1000 {
            let p=position(gain(n as f32/1000.));
            assert!(step(p,delta,true)>p && step(p,delta,false)<p);
        }
    }
}
#[test]
fn scale_preserves_saved_volume(){
    assert_eq!(gain(f32::NAN),0.);
    assert_eq!(gain(0.),0.);
    assert_eq!(gain(1.),1.);
    assert!(gain(0.2)<0.01);
    for n in 1..=1000 {
        let x=n as f32/1000.;
        assert!(gain(x)>gain(x-0.001));
        assert!((gain(position(x))-x).abs()<0.000001);
    }
}
