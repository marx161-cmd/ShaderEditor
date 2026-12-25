//! npu-smoke-cli [model] [calls] -- the npu_smoke module's code as a plain binary, run from /data/local/tmp for the
//! comparison with the in-app numbers.
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let model = a.get(1).cloned().unwrap_or_else(|| module_npu_smoke::DEFAULT_MODEL.to_string());
    let calls = a.get(2).and_then(|s| s.parse().ok()).unwrap_or(200usize);
    match module_npu_smoke::run_smoke(&model, calls) {
        Ok(r) => println!("{}", r.text(&format!("CLI pid {} exe {}", std::process::id(),
                                                std::env::current_exe().map(|p| p.display().to_string()).unwrap_or_default()))),
        Err(e) => { eprintln!("npu_smoke CLI FAILED: {e}"); std::process::exit(1); }
    }
}
