use slint_build::{CompilerConfiguration, EmbedResourcesKind};

/// The interface exists on Android only. Every other target builds the engine alone, for its tests.
fn main() {
    println!("cargo::rerun-if-changed=../../ui");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        let config = CompilerConfiguration::new()
            .with_style("material".into())
            .embed_resources(EmbedResourcesKind::EmbedFiles);
        slint_build::compile_with_config("../../ui/app.slint", config).expect("the interface compiles");
    }
}
