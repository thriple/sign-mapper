//! JNI entry point for `com.signmapper.app.splat.SplatNative`.

use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::jstring;
use std::path::Path;

/// `external fun nativeTrain(datasetDir: String, outDir: String, settingsJson: String,
///  listener: SplatNative.Listener): String`
///
/// Returns "finished", "cancelled", or "error: <message>". The listener's
/// `onProgress(iter: Int, total: Int, splats: Int, seconds: Float, psnr: Float): Boolean`
/// is called after every step (psnr is NaN until measured); returning false stops the run
/// after writing a checkpoint.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_signmapper_app_splat_SplatNative_nativeTrain<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    dataset_dir: JString<'local>,
    out_dir: JString<'local>,
    settings_json: JString<'local>,
    listener: JObject<'local>,
) -> jstring {
    let _ = android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("memap-splat"),
    );
    let out_path: Option<String> = env.get_string(&out_dir).ok().map(Into::into);
    // A panic anywhere in training (e.g. the GPU running out of memory) must not abort the app:
    // catch it on this thread and report it as an error. The hook also writes the message to
    // `<out>/crash.txt` first, so it survives even a panic that can't be caught (another thread,
    // or an abort), and the app can show it next time.
    if let Some(dir) = out_path.clone() {
        std::panic::set_hook(Box::new(move |info| {
            let msg = format!("{info}");
            log::error!("panic: {msg}");
            let _ = std::fs::write(Path::new(&dir).join("crash.txt"), &msg);
        }));
    }
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> anyhow::Result<String> {
        let dataset: String = env.get_string(&dataset_dir)?.into();
        let out: String = out_path.clone().ok_or_else(|| anyhow::anyhow!("bad output folder"))?;
        let json: String = env.get_string(&settings_json)?.into();
        let settings = crate::Settings::from_json(&json)?;
        let mut callback = |p: crate::Progress| -> bool {
            let psnr = p.eval.map_or(f32::NAN, |e| e.psnr);
            env.call_method(
                &listener,
                "onProgress",
                "(IIIFF)Z",
                &[
                    JValue::Int(p.iter as i32),
                    JValue::Int(p.total as i32),
                    JValue::Int(p.splats as i32),
                    JValue::Float(p.elapsed.as_secs_f32()),
                    JValue::Float(psnr),
                ],
            )
            .and_then(|v| v.z())
            .unwrap_or(false)
        };
        let outcome =
            crate::train_blocking(Path::new(&dataset), Path::new(&out), &settings, &mut callback)?;
        Ok(match outcome {
            crate::Outcome::Finished => "finished".into(),
            crate::Outcome::Cancelled => "cancelled".into(),
        })
    }));
    let _ = std::panic::take_hook();
    let text = match result {
        Ok(Ok(s)) => s,
        Ok(Err(e)) => {
            log::error!("{e:#}");
            format!("error: {e:#}")
        }
        Err(payload) => {
            let msg = payload
                .downcast_ref::<String>()
                .cloned()
                .or_else(|| payload.downcast_ref::<&str>().map(|s| s.to_string()))
                .unwrap_or_else(|| "unknown".into());
            format!("error: crashed: {msg}")
        }
    };
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
