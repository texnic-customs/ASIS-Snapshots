// State and player always keep linear amplitude. Only the UI changes scale.
pub fn gain(p:f32)->f32 {if p.is_finite(){p.clamp(0.,1.).powi(3)} else {0.}}
pub fn position(v:f32)->f32 {if v.is_finite(){v.clamp(0.,1.).cbrt()}else{0.}}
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
