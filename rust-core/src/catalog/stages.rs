//! Offline diagnosis only. A conditional chain must never become one catalog entry.
use super::compile;

#[derive(Debug)]
enum Action {
    Disorder,
    Native(String),
}

impl Action {
    fn parse(args: &[&str]) -> Option<Self> {
        if let ["--disorder", value] = args {
            return (super::number(value) && (1..=16384).contains(&value.parse::<usize>().ok()?))
                .then_some(Self::Disorder);
        }
        // Each action must consume all arguments and belong to this dialect.
        if !args.first()?.starts_with('-') {
            return None;
        }
        let (kind, plan) = compile(args, true).ok()?;
        (kind == "byedpi").then_some(Self::Native(plan))
    }

    fn json(&self) -> String {
        match self {
            Self::Disorder => r#"{"action":"disorder","native":false}"#.into(),
            Self::Native(plan) => format!(r#"{{"action":"{plan}","native":true}}"#),
        }
    }
}

#[derive(Debug)]
pub(super) struct Stages(Action, Action);

impl Stages {
    pub(super) fn parse(words: &[&str]) -> Option<Self> {
        let (launcher, args) = words.split_first()?;
        if !launcher.eq_ignore_ascii_case("ciadpi") && !launcher.eq_ignore_ascii_case("ciadpi.exe") {
            return None;
        }
        let i = args.iter().position(|&s| s == "--auto=torst")?;
        Some(Self(Action::parse(&args[..i])?, Action::parse(&args[i + 1..])?))
    }

    pub(super) fn field(&self) -> String {
        format!(
            r#","stages":{{"initial":{},"trigger":"torst","trigger_native":false,"fallback":{}}}"#,
            self.0.json(), self.1.json()
        )
    }
}
