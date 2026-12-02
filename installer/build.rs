fn main() {
    slint_build::compile("ui/installer.slint").expect("Failed to compile installer UI");

    #[cfg(windows)]
    if std::path::Path::new("../assets/icon.ico").exists() {
        let mut res = winres::WindowsResource::new();
        res.set_icon("../assets/icon.ico");
        res.set("ProductName", "JioDive SBS Studio Installer");
        res.set("FileDescription", "Installer for JioDive SBS Studio");
        let _ = res.compile();
    }
}
