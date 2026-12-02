fn main() {
    slint_build::compile("ui/app.slint").expect("Failed to compile Slint UI");

    #[cfg(windows)]
    if std::path::Path::new("assets/icon.ico").exists() {
        let mut res = winres::WindowsResource::new();
        res.set_icon("assets/icon.ico");
        res.set("ProductName", "JioDive SBS Studio");
        res.set("FileDescription", "JioDive VR & Pixel 9a SBS Movie Converter");
        let _ = res.compile();
    }
}
