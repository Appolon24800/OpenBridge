use slint_build::{CompilerConfiguration, EmbedResourcesKind};

fn main() {
    // Icons and fonts are embedded as files, and drawn at the scale of the window.
    let config = CompilerConfiguration::new()
        .with_style("material".into())
        .embed_resources(EmbedResourcesKind::EmbedFiles);
    slint_build::compile_with_config("../../ui/app.slint", config).expect("the interface compiles");
}
