//! Preserve both stages. Only import chains with a dedicated runtime plan.
use super::compile;

#[derive(Debug)]
enum Action {
    Disorder(usize),
    Native(String),
}

impl Action {
    fn parse(args: &[&str]) -> Option<Self> {
        if let ["--disorder", value] = args {
            let position = value.parse::<usize>().ok()?;
            return (super::number(value) && (1..=16384).contains(&position))
                .then_some(Self::Disorder(position));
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
            Self::Disorder(1) => r#"{"action":"disorder:1","native":true}"#.into(),
            Self::Disorder(_) => r#"{"action":"disorder","native":false}"#.into(),
            Self::Native(plan) => format!(r#"{{"action":"{plan}","native":true}}"#),
        }
    }
}

#[derive(Debug)]
pub(super) struct Stages(Action, Action);

impl Stages {
    pub(super) fn parse(words: &[&str]) -> Option<Self> {
        let (launcher, args) = words.split_first()?;
        if !launcher.eq_ignore_ascii_case("ciadpi") && !launcher.eq_ignore_ascii_case("ciadpi.exe")
        {
            return None;
        }
        let i = args.iter().position(|&s| s == "--auto=torst")?;
        Some(Self(
            Action::parse(&args[..i])?,
            Action::parse(&args[i + 1..])?,
        ))
    }

    pub(super) fn plan(&self) -> Option<String> {
        match (&self.0, &self.1) {
            (Action::Disorder(1), Action::Native(plan)) if plan.strip_prefix("tlsrec:").and_then(crate::split::record_offset).is_some() => {
                Some(format!("disorder:1/torst/{plan}"))
            }
            _ => None,
        }
    }

    pub(super) fn field(&self) -> String {
        format!(
            r#","stages":{{"initial":{},"trigger":"torst","trigger_native":{},"fallback":{}}}"#,
            self.0.json(),
            self.plan().is_some(),
            self.1.json()
        )
    }
}
