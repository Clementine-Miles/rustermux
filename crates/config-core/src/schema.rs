use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
#[serde(untagged)]
pub enum ConfigValue {
    Boolean(bool),
    Integer(i64),
    Float(f64),
    String(String),
    Array(Vec<ConfigValue>),
    Table(BTreeMap<String, ConfigValue>),
}

pub type Snapshot = BTreeMap<String, ConfigValue>;

#[derive(Clone, Copy)]
enum DefaultValue {
    Boolean(bool),
    Integer(i64),
    Float(f64),
    String(&'static str),
    ExtraKeys,
    Table,
}

#[derive(Clone, Copy)]
enum Rule {
    Boolean,
    Integer(i64, i64),
    CursorBlink,
    FontSize,
    Icon,
    HeightScale,
    Choice(&'static [&'static str]),
    Color,
    Ansi,
    Path { font: bool },
    Shortcut { activation: bool },
    ExtraKeys,
}

struct Entry {
    path: &'static str,
    default: DefaultValue,
    rule: Rule,
}

const fn boolean(path: &'static str, default: bool) -> Entry {
    Entry {
        path,
        default: DefaultValue::Boolean(default),
        rule: Rule::Boolean,
    }
}

const fn integer(path: &'static str, default: i64, low: i64, high: i64) -> Entry {
    Entry {
        path,
        default: DefaultValue::Integer(default),
        rule: Rule::Integer(low, high),
    }
}

const fn choice(
    path: &'static str,
    default: &'static str,
    choices: &'static [&'static str],
) -> Entry {
    Entry {
        path,
        default: DefaultValue::String(default),
        rule: Rule::Choice(choices),
    }
}

const fn special(path: &'static str, default: DefaultValue, rule: Rule) -> Entry {
    Entry {
        path,
        default,
        rule,
    }
}

const fn color(path: &'static str) -> Entry {
    special(path, DefaultValue::String(""), Rule::Color)
}

const fn shortcut(path: &'static str, default: &'static str, activation: bool) -> Entry {
    special(
        path,
        DefaultValue::String(default),
        Rule::Shortcut { activation },
    )
}

const fn icon(path: &'static str, default: i64) -> Entry {
    special(path, DefaultValue::Integer(default), Rule::Icon)
}

// Version 1 declaration order determines which duplicate shortcut is reported first.
const SCHEMA: &[Entry] = &[
    integer("version", 1, 1, 1),
    choice("terminal.bell", "vibrate", &["beep", "ignore"]),
    choice("terminal.cursor-style", "block", &["underline", "bar"]),
    special(
        "terminal.cursor-blink-ms",
        DefaultValue::Integer(0),
        Rule::CursorBlink,
    ),
    integer("terminal.transcript-rows", 2000, 100, 50_000),
    integer("terminal.margin-horizontal", 3, 0, 100),
    integer("terminal.margin-vertical", 0, 0, 100),
    special(
        "terminal.working-directory",
        DefaultValue::String("~"),
        Rule::Path { font: false },
    ),
    integer("terminal.tmp-cleanup-days", 3, -1, 100_000),
    boolean("terminal.open-link-on-tap", false),
    choice("terminal.osc52-clipboard", "disabled", &["confirm"]),
    boolean("terminal.am-socket", true),
    choice(
        "fonts.family",
        "hack-nerd-font-mono",
        &["jetbrains-mono", "custom"],
    ),
    special(
        "fonts.custom-path",
        DefaultValue::String("~/.termux/font.ttf"),
        Rule::Path { font: true },
    ),
    special("fonts.size-px", DefaultValue::Integer(0), Rule::FontSize),
    choice(
        "colors.palette",
        "gruvbox-material-dark-medium",
        &[
            "gruvbox-dark",
            "gruvbox-light",
            "gruvbox-material-dark-hard",
            "gruvbox-material-light-hard",
            "gruvbox-material-dark-soft",
            "gruvbox-material-light-medium",
            "gruvbox-material-light-soft",
            "custom",
        ],
    ),
    color("colors.background"),
    color("colors.foreground"),
    color("colors.cursor"),
    color("colors.selection"),
    special("colors.ansi", DefaultValue::Table, Rule::Ansi),
    boolean("input.soft-keyboard", true),
    boolean("input.soft-keyboard-without-hardware", false),
    boolean("input.hide-soft-keyboard-on-start", false),
    choice("input.keyboard-toggle", "show/hide", &["enable/disable"]),
    choice("input.back-key", "back", &["escape"]),
    choice("input.volume-keys", "virtual", &["volume"]),
    boolean("input.character-based-input", false),
    boolean("input.ctrl-space-workaround", false),
    boolean("extra-keys.visible", true),
    boolean("extra-keys.all-caps", true),
    choice(
        "extra-keys.style",
        "default",
        &["arrows-only", "arrows-all", "all", "none"],
    ),
    special(
        "extra-keys.height-scale",
        DefaultValue::Float(1.0),
        Rule::HeightScale,
    ),
    special("extra-keys.rows", DefaultValue::ExtraKeys, Rule::ExtraKeys),
    choice("interface.night-mode", "system", &["true", "false"]),
    boolean("interface.keep-screen-on", false),
    boolean("interface.keyboard-insets", true),
    boolean("interface.fullscreen", false),
    boolean("interface.fullscreen-workaround", false),
    color("interface.background"),
    color("interface.foreground"),
    color("interface.accent"),
    boolean("sessions.show-tab-bar", true),
    boolean("sessions.show-switch-toast", true),
    shortcut("shortcuts.toggle-control", "ctrl+alt+shift+space", true),
    shortcut("shortcuts.create", "n", false),
    shortcut("shortcuts.previous", "left", false),
    shortcut("shortcuts.next", "right", false),
    shortcut("shortcuts.rename", "r", false),
    shortcut("shortcuts.terminate", "x", false),
    shortcut("shortcuts.close", "c", false),
    shortcut("shortcuts.move-left", "shift+left", false),
    shortcut("shortcuts.move-right", "shift+right", false),
    shortcut("shortcuts.toggle-tab-bar", "b", false),
    integer("preferences.log-level", 1, 0, 3),
    boolean("preferences.key-logging", false),
    boolean("preferences.crash-notifications", true),
    boolean("preferences.disable-file-share-receiver", false),
    boolean("preferences.disable-file-view-receiver", false),
    icon("icons.keyboard", 0xf030c),
    icon("icons.settings", 0xeb51),
    icon("icons.new-session", 0xf067),
    icon("icons.session-mode", 0xf03a),
];

pub fn defaults() -> Snapshot {
    SCHEMA
        .iter()
        .map(|entry| (entry.path.into(), entry.default.value()))
        .collect()
}

impl DefaultValue {
    fn value(self) -> ConfigValue {
        match self {
            Self::Boolean(value) => ConfigValue::Boolean(value),
            Self::Integer(value) => ConfigValue::Integer(value),
            Self::Float(value) => ConfigValue::Float(value),
            Self::String(value) => ConfigValue::String(value.into()),
            Self::Table => ConfigValue::Table(BTreeMap::new()),
            Self::ExtraKeys => {
                let key = |value: &str| ConfigValue::String(value.into());
                let popup = ConfigValue::Table(BTreeMap::from([
                    ("key".into(), key("-")),
                    ("popup".into(), key("|")),
                ]));
                ConfigValue::Array(vec![
                    ConfigValue::Array(vec![
                        key("ESC"),
                        key("/"),
                        popup,
                        key("HOME"),
                        key("UP"),
                        key("END"),
                        key("PGUP"),
                    ]),
                    ConfigValue::Array(
                        ["TAB", "CTRL", "ALT", "LEFT", "DOWN", "RIGHT", "PGDN"]
                            .into_iter()
                            .map(key)
                            .collect(),
                    ),
                ])
            }
        }
    }
}

pub(crate) fn paths() -> impl Iterator<Item = &'static str> {
    SCHEMA.iter().map(|entry| entry.path)
}

pub fn validate_value(path: &str, value: ConfigValue) -> Option<ConfigValue> {
    let entry = SCHEMA.iter().find(|entry| entry.path == path)?;
    let valid = match (entry.rule, &value) {
        (Rule::Boolean, ConfigValue::Boolean(_)) => true,
        (Rule::Integer(low, high), ConfigValue::Integer(number)) => (low..=high).contains(number),
        (Rule::CursorBlink, ConfigValue::Integer(number)) => *number == 0 || (100..=2000).contains(number),
        (Rule::FontSize, ConfigValue::Integer(number)) => *number == 0 || (4..=256).contains(number),
        (Rule::Icon, ConfigValue::Integer(number)) => {
            *number >= 0x20 && u32::try_from(*number).ok().and_then(char::from_u32).is_some()
        }
        (Rule::HeightScale, ConfigValue::Float(number)) => (0.4..=3.0).contains(number),
        (Rule::HeightScale, ConfigValue::Integer(number)) if (1..=3).contains(number) => {
            return Some(ConfigValue::Float(*number as f64));
        }
        (Rule::Choice(choices), ConfigValue::String(text)) => {
            matches!(entry.default, DefaultValue::String(default) if text == default) || choices.contains(&text.as_str())
        }
        (Rule::Color, ConfigValue::String(text)) => text.is_empty() || is_color(text),
        (Rule::Ansi, ConfigValue::Table(colors)) => colors.iter().all(|(index, value)| {
            !index.is_empty()
                && index.bytes().all(|byte| byte.is_ascii_digit())
                && (index.len() == 1 || !index.starts_with('0'))
                && index.parse::<u8>().is_ok()
                && matches!(value, ConfigValue::String(text) if is_color(text))
        }),
        (Rule::Path { font }, ConfigValue::String(text)) => valid_path(text, font),
        (Rule::Shortcut { activation }, ConfigValue::String(text)) => {
            text.is_empty() || shortcut_chord(text).is_some_and(|(_, modifiers)| !activation || modifiers.count_ones() >= 2)
        }
        (Rule::ExtraKeys, ConfigValue::Array(rows)) => {
            rows.len() <= 6 && rows.iter().all(|row| {
                matches!(row, ConfigValue::Array(keys) if (1..=16).contains(&keys.len()) && keys.iter().all(|key| valid_extra_key(key, true)))
            })
        }
        _ => false,
    };
    valid.then_some(value)
}

fn is_color(text: &str) -> bool {
    text.strip_prefix('#')
        .is_some_and(|hex| hex.len() == 6 && hex.bytes().all(|byte| byte.is_ascii_hexdigit()))
}

fn valid_path(text: &str, font: bool) -> bool {
    !text.is_empty()
        && text.encode_utf16().count() <= 4096
        && !text.chars().any(char::is_control)
        && (!font || !text.split('/').any(|part| part == ".."))
}

fn valid_extra_key(value: &ConfigValue, allow_popup: bool) -> bool {
    match value {
        ConfigValue::String(text) => !text.is_empty() && text.encode_utf16().count() <= 512,
        ConfigValue::Table(values) => values.contains_key("key") != values.contains_key("macro")
            && values.iter().all(|(name, value)| match name.as_str() {
                "key" | "macro" | "display" => {
                    matches!(value, ConfigValue::String(text) if text.encode_utf16().count() <= 512)
                }
                "popup" if allow_popup => valid_extra_key(value, false),
                _ => false,
            }),
        _ => false,
    }
}

fn shortcut_chord(text: &str) -> Option<(String, u8)> {
    let lowered = text.to_lowercase();
    let mut parts = lowered.rsplit('+');
    let key = parts.next()?;
    let named = [
        "space", "left", "right", "up", "down", "enter", "escape", "tab",
    ];
    if !named.contains(&key) && (key.len() != 1 || !key.as_bytes()[0].is_ascii_alphanumeric()) {
        return None;
    }
    let mut modifiers = 0;
    for part in parts {
        let bit = match part {
            "ctrl" => 1,
            "alt" => 2,
            "shift" => 4,
            _ => return None,
        };
        if modifiers & bit != 0 {
            return None;
        }
        modifiers |= bit;
    }
    Some((key.into(), modifiers))
}

pub fn validate_shortcuts(snapshot: &Snapshot) -> Result<(), String> {
    let mut by_chord = BTreeMap::new();
    for entry in SCHEMA {
        if !matches!(entry.rule, Rule::Shortcut { .. }) {
            continue;
        }
        let Some(ConfigValue::String(text)) = snapshot.get(entry.path) else {
            continue;
        };
        let Some(chord) = shortcut_chord(text) else {
            continue;
        };
        if chord.0 == "escape" {
            return Err(format!(
                "{} uses Escape, which exits session controls.",
                entry.path
            ));
        }
        if let Some(previous) = by_chord.insert(chord, entry.path) {
            return Err(format!("{} conflicts with {previous}.", entry.path));
        }
    }
    Ok(())
}
