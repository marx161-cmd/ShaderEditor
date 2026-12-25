//! The host against the real demo module, through dlopen, on comrade (x86).  Run: native/check.sh
//! (it builds target/debug/libmodule_demo.so first; DEMO_SO overrides the path).
use shadermodhost::{Ctl, Session};
use std::time::{Duration, Instant};

fn so() -> String {
    std::env::var("DEMO_SO").unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../target/debug/libmodule_demo.so").into())
}

fn wait_for<F: Fn() -> bool>(ms: u64, f: F) -> bool {
    let t = Instant::now();
    while t.elapsed() < Duration::from_millis(ms) {
        if f() { return true; }
        std::thread::sleep(Duration::from_millis(10));
    }
    f()
}

fn steps(s: &Session) -> u64 { s.shared.steps.load(std::sync::atomic::Ordering::Relaxed) }

/// a valid version-4 inbox with `ptrs` pointers (canvas 900x2000, y up)
fn write_inbox(p: *mut u8, len: usize, seq: u32, ptrs: &[[f32; 2]], boops: i32) {
    let b = unsafe { std::slice::from_raw_parts_mut(p, len) };
    let put = |b: &mut [u8], o: usize, v: &[u8]| b[o..o + v.len()].copy_from_slice(v);
    put(b, 8, &(seq | 1).to_le_bytes());
    put(b, 0, &0x3149_4252u32.to_le_bytes());
    put(b, 4, &4i32.to_le_bytes());
    put(b, 12, &1i32.to_le_bytes());
    put(b, 24, &900f32.to_le_bytes());
    put(b, 28, &2000f32.to_le_bytes());
    put(b, 64, &boops.to_le_bytes());
    put(b, 88, &(ptrs.len() as i32).to_le_bytes());
    for (k, q) in ptrs.iter().enumerate() {
        put(b, 100 + 8 * k, &q[0].to_le_bytes());
        put(b, 104 + 8 * k, &q[1].to_le_bytes());
    }
    put(b, 8, &((seq | 1) + 1).to_le_bytes());
}

fn ctl(id: &str, kind: u32, value: f32, text: &str) -> Ctl { Ctl { id: id.into(), kind, value, text: text.into() } }

#[test]
fn demo_module_end_to_end() {
    let mut s = Session::load(&so(), "demo", vec![("rate".into(), "30".into())]).expect("load demo");
    assert!(wait_for(2000, || s.shared.created.load(std::sync::atomic::Ordering::Acquire)), "create ran");
    // hidden at load: no steps
    std::thread::sleep(Duration::from_millis(150));
    assert_eq!(steps(&s), 0, "no steps while hidden");

    // the shader declares the texture, the app draws frames (inbox), the wallpaper is visible
    let tex = s.declare_texture("demo_cells", 90, 200, 5).expect("texture slot");
    let (ip, il) = s.inbox(196 + 4);
    write_inbox(ip, il, 2, &[], 0);
    s.set_visible(true);
    std::thread::sleep(Duration::from_millis(1000));
    let n1 = steps(&s);
    assert!((24..=36).contains(&n1), "~30 steps in 1 s, got {n1}");
    let f = tex.acquire();
    assert!(f >= 0, "a published frame");
    assert_eq!(tex.acquire(), -1, "nothing newer right after taking it");

    // a finger in the middle of the canvas paints cells in the middle of the grid
    write_inbox(ip, il, 4, &[[450.0, 1000.0]], 3);
    std::thread::sleep(Duration::from_millis(200));
    let i = tex.acquire();
    assert!(i >= 0);
    let (bp, bl) = tex.buffer(i as usize);
    let buf = unsafe { std::slice::from_raw_parts(bp, bl) };
    assert_eq!(bl, 90 * 200);
    assert!(buf[100 * 90 + 45] > 200, "touched cell is hot: {}", buf[100 * 90 + 45]);
    write_inbox(ip, il, 6, &[], 3);

    // controls in memory: rain + a button press + text
    s.set_controls(vec![ctl("pattern", 0, 1.0, ""), ctl("burst", 5, 0.0, ""), ctl("word", 3, 0.0, "hello sand")]);
    std::thread::sleep(Duration::from_millis(100));
    s.set_controls(vec![ctl("pattern", 0, 1.0, ""), ctl("burst", 5, 1.0, ""), ctl("word", 3, 0.0, "hello sand")]);
    assert!(wait_for(1500, || { let t = s.status().0; t.contains("rain") && t.contains("bursts 1") && t.contains("hello sand") }),
            "status shows the controls: {}", s.status().0);
    assert!(s.status().0.contains("fingers 0") || s.status().0.contains("taps 3"), "{}", s.status().0);

    // feed records reach the feed region in the old file layout
    let (fp, fl) = s.feed_out();
    let feed = unsafe { std::slice::from_raw_parts(fp, fl) };
    assert_eq!(&feed[0..4], b"RBF1");
    let n = u32::from_le_bytes(feed[12..16].try_into().unwrap());
    assert_eq!(n, 3);
    assert_eq!(&feed[64..74], b"u_demoStep");

    // hidden = paused (state kept), visible again = resumes
    s.set_visible(false);
    std::thread::sleep(Duration::from_millis(100));
    let a = steps(&s);
    std::thread::sleep(Duration::from_millis(400));
    assert_eq!(steps(&s), a, "no steps while hidden");
    s.set_visible(true);
    std::thread::sleep(Duration::from_millis(300));
    assert!(steps(&s) > a, "resumed");

    // slow-down: battery saver halves the rate
    s.set_power(0.5, 1);
    std::thread::sleep(Duration::from_millis(100));
    let b = steps(&s);
    std::thread::sleep(Duration::from_millis(1000));
    let d = steps(&s) - b;
    assert!((11..=19).contains(&d), "~15 steps/s at slow 0.5, got {d}");

    // the same texture declared again (shader reload, same size) = the same slot
    let tex2 = s.declare_texture("demo_cells", 90, 200, 5).unwrap();
    assert!(std::sync::Arc::ptr_eq(&tex, &tex2));
    eprintln!("info: {}", s.info());
    eprintln!("status:\n{}", s.status().0);
    s.stop();
    assert!(s.info().contains("created=true"));
    drop(s);
}

#[test]
fn missing_library_is_an_error_not_a_crash() {
    let e = Session::load("/nonexistent/libmodule_nothing.so", "nothing", vec![]).err().expect("error");
    assert!(e.contains("dlopen"), "{e}");
}
