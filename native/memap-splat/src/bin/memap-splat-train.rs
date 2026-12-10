//! Desktop runner for testing: `memap-splat-train <dataset dir> <out dir> [settings.json]`.

use std::path::Path;

fn main() -> anyhow::Result<()> {
    env_logger::Builder::from_env(env_logger::Env::default().default_filter_or("info")).init();
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 3 {
        anyhow::bail!("usage: memap-splat-train <dataset dir> <out dir> [settings.json]");
    }
    let json = match args.get(3) {
        Some(p) => std::fs::read_to_string(p)?,
        None => String::new(),
    };
    let settings = memap_splat::Settings::from_json(&json)?;
    let outcome = memap_splat::train_blocking(
        Path::new(&args[1]),
        Path::new(&args[2]),
        &settings,
        &mut |p| {
            if p.iter % 10 == 0 || p.iter == p.total {
                println!(
                    "step {}/{}  splats {}  {:.1}s{}",
                    p.iter,
                    p.total,
                    p.splats,
                    p.elapsed.as_secs_f32(),
                    p.eval
                        .map(|e| format!("  PSNR {:.2} SSIM {:.3}", e.psnr, e.ssim))
                        .unwrap_or_default()
                );
            }
            true
        },
    )?;
    println!("{outcome:?}");
    Ok(())
}
