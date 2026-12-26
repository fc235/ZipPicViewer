fn main() {
    #[cfg(windows)]
    {
        let icon_path = std::path::Path::new("assets/app_icon.ico");
        if icon_path.exists() {
            let mut res = winres::WindowsResource::new();
            res.set_icon(icon_path.to_str().unwrap());
            let _ = res.compile();
        }
    }
}
