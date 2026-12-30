//! An editable set of HTTPS endpoints. This API never performs network I/O.
pub const DEFAULT_CHECK_SITES: &str = "\
YouTube https://www.youtube.com/
YouTube · обложки https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg
Telegram Web https://web.telegram.org/
WhatsApp Web https://web.whatsapp.com/
Instagram https://www.instagram.com/
Facebook https://www.facebook.com/
Discord https://discord.com/
Контроль · Яндекс https://ya.ru/";
pub const MAX_CHECK_BYTES: usize = 16384;

#[derive(Default, Debug, Clone)]
pub struct CheckSites(Option<String>);

impl CheckSites {
    pub fn get(&self) -> &str {
        self.0.as_deref().unwrap_or(DEFAULT_CHECK_SITES)
    }

    pub fn reset(&mut self) {
        self.0 = None;
    }

    /// One display name and HTTPS URL per line. Failure preserves the previous list.
    pub fn replace(&mut self, text: &str) -> Result<(), &'static str> {
        if text.len() > MAX_CHECK_BYTES {
            return Err("list too large");
        }
        let mut names = std::collections::HashSet::new();
        let mut urls = std::collections::HashSet::new();
        let mut lines = Vec::new();
        for line in text.lines().map(str::trim).filter(|s| !s.is_empty()) {
            let (name, url) = line.rsplit_once(char::is_whitespace).ok_or("missing name")?;
            let name = name.trim();
            if name.is_empty() || name.chars().count() > 36 || name.chars().any(char::is_control)
                || !valid_url(url) || lines.len() >= 32 {
                return Err("invalid entry");
            }
            if !names.insert(name.to_lowercase()) || !urls.insert(url) {
                return Err("duplicate entry");
            }
            lines.push(format!("{name} {url}"));
        }
        if lines.is_empty() { return Err("empty list"); }
        self.0 = Some(lines.join("\n"));
        Ok(())
    }
}

fn valid_url(url: &str) -> bool {
    let Some(rest) = url.strip_prefix("https://") else { return false };
    let host = rest.split('/').next().unwrap_or_default();
    host.len() <= 253 && host.contains('.') && host.rsplit('.').next()
        .is_some_and(|s| s.bytes().any(|b| b.is_ascii_alphabetic()))
        && host.split('.').all(|s| !s.is_empty() && s.len() <= 63
            && !s.starts_with('-') && !s.ends_with('-')
            && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-'))
        && url.len() <= 1024 && url.bytes().all(|b| b.is_ascii_graphic())
        && !url.contains(['#', '\\', '[', ']', '{', '}'])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn edit_and_reset() {
        let mut sites = CheckSites::default();
        assert_eq!(sites.get(), DEFAULT_CHECK_SITES);
        sites.replace(DEFAULT_CHECK_SITES).unwrap();
        let custom = "Тест сайта https://example.org/";
        sites.replace(custom).unwrap();
        for bad in ["", "A http://example.org/", "A https://x@y.org/", "A https://127.0.0.1/",
                    "A https://a.org/\na https://b.org/", "A https://a.org/\nB https://a.org/"] {
            assert!(sites.replace(bad).is_err());
            assert_eq!(sites.get(), custom);
        }
        sites.reset();
        assert_eq!(sites.get(), DEFAULT_CHECK_SITES);
    }
}
