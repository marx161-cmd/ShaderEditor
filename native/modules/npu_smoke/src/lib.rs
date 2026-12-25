//! module "npu_smoke" (throwaway): load one small compiled G5 graph and run it N times on the NPU from inside
//! ShaderEditor's process. The result goes to the status text, logcat (tag Module.npu_smoke) and
//! ~/.shader/feeds/npu_smoke.result (so it can be read over ssh without the screen).
//! Params: MODULE_PARAM_model <path> (default: the 1.1 MB gesture step graph), MODULE_PARAM_calls <n> (default 200),
//! MODULE_PARAM_litert / MODULE_PARAM_dispatch (default: the /data/local/tmp/pilot_g5 copies, as for the brains).
use shader_module::{export_module, Host, Module, Params, Step};

pub const DEFAULT_MODEL: &str =
    "/data/data/com.termux/files/home/npu_models/pilot/gstep/gesture_step_K4_R128_g5_half.tflite";

pub struct Report {
    pub load_ms: f64,
    pub n_in: usize,
    pub n_out: usize,
    pub calls: usize,
    pub run_ms: Vec<f64>,  // g5_npu::last_run_ms per call (after one warm-up)
    pub wall_ms: Vec<f64>, // set inputs + run + read outputs
    pub out0: Vec<f32>,
}

fn pct(v: &[f64], p: f64) -> f64 {
    if v.is_empty() { return 0.0; }
    let mut s = v.to_vec();
    s.sort_by(|a, b| a.partial_cmp(b).unwrap());
    s[((s.len() - 1) as f64 * p).round() as usize]
}

impl Report {
    pub fn text(&self, where_: &str) -> String {
        format!(
            "npu_smoke {where_}: model loaded in {:.0} ms, {} in / {} out, {} calls\n  NPU run ms p50 {:.3} p90 {:.3} min {:.3}\n  wall ms (in+run+out) p50 {:.3} p90 {:.3}\n  out0[0..4] {:?}",
            self.load_ms, self.n_in, self.n_out, self.calls,
            pct(&self.run_ms, 0.5), pct(&self.run_ms, 0.9), self.run_ms.iter().cloned().fold(f64::MAX, f64::min),
            pct(&self.wall_ms, 0.5), pct(&self.wall_ms, 0.9),
            &self.out0[..self.out0.len().min(4)])
    }
}

/// The same code inside the app (module) and from /data/local/tmp (npu-smoke-cli).
pub fn run_smoke(model: &str, calls: usize) -> Result<Report, String> {
    let t0 = std::time::Instant::now();
    let m = g5_npu::Model::load(model)?;
    let load_ms = t0.elapsed().as_secs_f64() * 1e3;
    let (n_in, n_out) = (m.n_in(), m.n_out());
    for k in 0..n_in { m.fill_in(k, 0.0)?; }
    let inputs: Vec<Vec<f32>> = (0..n_in).map(|k| vec![0.0f32; m.in_bytes(k) / 4]).collect();
    let mut out0 = vec![0f32; if n_out > 0 { m.out_bytes(0) / 4 } else { 0 }];
    m.run()?; // warm-up
    let mut run_ms = Vec::with_capacity(calls);
    let mut wall_ms = Vec::with_capacity(calls);
    for _ in 0..calls {
        let t = std::time::Instant::now();
        for (k, v) in inputs.iter().enumerate() { m.set_in(k, v)?; }
        m.run()?;
        run_ms.push(g5_npu::last_run_ms());
        if n_out > 0 { m.get_out(0, &mut out0)?; }
        wall_ms.push(t.elapsed().as_secs_f64() * 1e3);
    }
    Ok(Report { load_ms, n_in, n_out, calls, run_ms, wall_ms, out0 })
}

pub struct NpuSmoke {
    model: String,
    calls: usize,
    done: bool,
}

impl Module for NpuSmoke {
    fn create(host: &Host, p: &Params) -> Result<Self, String> {
        // g5-npu reads these at init (process-wide; only this module uses them)
        if let Some(v) = p.get("litert") { std::env::set_var("PILOT_G5_LITERT", v); }
        if let Some(v) = p.get("dispatch") { std::env::set_var("PILOT_G5_DISPATCH", v); }
        host.set_rate(1.0);
        host.set_status("npu_smoke: waiting for the first visible step");
        Ok(NpuSmoke { model: p.get_or("model", DEFAULT_MODEL).to_string(), calls: p.parse("calls", 200usize), done: false })
    }

    fn step(&mut self, host: &Host, _s: &Step) {
        if self.done { return; }
        self.done = true;
        host.set_rate(0.0);
        host.log(&format!("npu_smoke: loading {} (pid {})", self.model, std::process::id()));
        let text = match run_smoke(&self.model, self.calls) {
            Ok(r) => r.text(&format!("IN ShaderEditor pid {}", std::process::id())),
            Err(e) => format!("npu_smoke FAILED in ShaderEditor pid {}: {e}", std::process::id()),
        };
        host.log(&text);
        host.set_status(&text);
        let out = format!("{}/.shader/feeds/npu_smoke.result", host.home_dir());
        let _ = std::fs::write(&out, format!("{text}\n"));
    }
}

export_module!(NpuSmoke, "npu_smoke");
