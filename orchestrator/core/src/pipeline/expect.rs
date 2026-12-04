//! A step's gate: what its result must say for the pipeline to go on.
//!
//! `expect` maps a dotted path in the result to a matcher:
//!
//! - a plain value is equality (`"differ": 0`, `"state": "done"`);
//! - an object of operators (every key is one; compare a whole object with `eq`): `eq`, `ne`, `min`, `max`, `lt`, `gt`, `in`, `contains`, `matches`
//!   (a regular expression), `exists`, `len`, `minLen`, `maxLen`.
//!
//! Text gates (`text`/`notText` on a tool's text, `stdout`/`notStdout` on a process's output) take a
//! string or a list of them, every one of which must hold: plain text is a substring, `/.../` is a
//! regular expression.
//!
//! Pure: values in, a list of what failed out.

use regex::Regex;
use serde_json::{Map, Value};

const OPERATORS: &[&str] = &[
    "eq", "ne", "min", "max", "lt", "gt", "in", "contains", "matches", "exists", "len", "minLen", "maxLen",
];

/// The value a dotted path names in `root`: object keys, and numbers as array indices.
pub fn at_path<'a>(root: &'a Value, path: &str) -> Option<&'a Value> {
    if path.is_empty() {
        return Some(root);
    }
    let mut value = root;
    for part in path.split('.') {
        value = match value {
            Value::Object(map) => map.get(part)?,
            Value::Array(items) => items.get(part.parse::<usize>().ok()?)?,
            _ => return None,
        };
    }
    Some(value)
}

/// Checks every path of `expect` against `result`. Empty when all hold.
pub fn check(expect: &Map<String, Value>, result: &Value) -> Vec<String> {
    let mut failures = Vec::new();
    for (path, matcher) in expect {
        let actual = at_path(result, path);
        if let Some(why) = check_one(path, matcher, actual) {
            failures.push(why);
        }
    }
    failures
}

/// Whether a matcher is a valid one, for the dry run and submit: so a typo in an operator is caught
/// before a pipeline has run for an hour, not at the gate.
pub fn validate(path: &str, matcher: &Value) -> Result<(), String> {
    let Value::Object(map) = matcher else {
        return Ok(());
    };
    for (key, operand) in map {
        if !OPERATORS.contains(&key.as_str()) {
            return Err(format!(
                "expect '{path}': '{key}' is not an operator. Operators: {}.",
                OPERATORS.join(", ")
            ));
        }
        match key.as_str() {
            "min" | "max" | "lt" | "gt" if !operand.is_number() => {
                return Err(format!("expect '{path}': '{key}' takes a number."));
            }
            "len" | "minLen" | "maxLen" if !operand.is_u64() => {
                return Err(format!("expect '{path}': '{key}' takes a whole number."));
            }
            "in" if !operand.is_array() => return Err(format!("expect '{path}': 'in' takes a list.")),
            "exists" if !operand.is_boolean() => {
                return Err(format!("expect '{path}': 'exists' takes true or false."));
            }
            "matches" => {
                let Some(pattern) = operand.as_str() else {
                    return Err(format!("expect '{path}': 'matches' takes a regular expression."));
                };
                Regex::new(pattern).map_err(|error| format!("expect '{path}': {error}"))?;
            }
            _ => {}
        }
    }
    Ok(())
}

fn check_one(path: &str, matcher: &Value, actual: Option<&Value>) -> Option<String> {
    let shown = |value: Option<&Value>| match value {
        None => "missing".to_string(),
        Some(value) => short(value),
    };
    let operators = matcher.as_object().filter(|map| !map.is_empty());
    let Some(operators) = operators else {
        return match actual {
            Some(actual) if same(actual, matcher) => None,
            _ => Some(format!(
                "{path} is {}, expected {}",
                shown(actual),
                short(matcher)
            )),
        };
    };
    for (operator, operand) in operators {
        let holds = match operator.as_str() {
            "exists" => actual.is_some() == operand.as_bool().unwrap_or(true),
            "eq" => actual.is_some_and(|actual| same(actual, operand)),
            "ne" => !actual.is_some_and(|actual| same(actual, operand)),
            "min" => number(actual).is_some_and(|n| n >= operand.as_f64().unwrap_or(f64::NAN)),
            "max" => number(actual).is_some_and(|n| n <= operand.as_f64().unwrap_or(f64::NAN)),
            "lt" => number(actual).is_some_and(|n| n < operand.as_f64().unwrap_or(f64::NAN)),
            "gt" => number(actual).is_some_and(|n| n > operand.as_f64().unwrap_or(f64::NAN)),
            "in" => actual.is_some_and(|actual| {
                operand
                    .as_array()
                    .is_some_and(|options| options.iter().any(|option| same(actual, option)))
            }),
            "contains" => actual.is_some_and(|actual| match (actual, operand) {
                (Value::String(text), Value::String(part)) => text.contains(part.as_str()),
                (Value::Array(items), wanted) => items.iter().any(|item| same(item, wanted)),
                _ => false,
            }),
            "matches" => actual.is_some_and(|actual| {
                let text = match actual {
                    Value::String(text) => text.clone(),
                    other => other.to_string(),
                };
                operand
                    .as_str()
                    .and_then(|pattern| Regex::new(pattern).ok())
                    .is_some_and(|regex| regex.is_match(&text))
            }),
            "len" | "minLen" | "maxLen" => {
                let length = actual.and_then(length);
                let wanted = operand.as_u64().unwrap_or(0) as usize;
                length.is_some_and(|length| match operator.as_str() {
                    "len" => length == wanted,
                    "minLen" => length >= wanted,
                    _ => length <= wanted,
                })
            }
            _ => true,
        };
        if !holds {
            let measured = if operator.ends_with("en") {
                actual
                    .and_then(length)
                    .map(|length| format!("of length {length}"))
                    .unwrap_or_else(|| shown(actual))
            } else {
                shown(actual)
            };
            return Some(format!(
                "{path} is {measured}, expected {operator} {}",
                short(operand)
            ));
        }
    }
    None
}

/// Checks text against a text gate. `negate` is for `notText`/`notStdout`: none may match.
pub fn check_text(name: &str, gate: &Value, text: &str, negate: bool) -> Vec<String> {
    let patterns: Vec<&str> = match gate {
        Value::String(one) => vec![one.as_str()],
        Value::Array(many) => many.iter().filter_map(Value::as_str).collect(),
        _ => return vec![format!("{name} takes text or a list of texts")],
    };
    let mut failures = Vec::new();
    for pattern in patterns {
        let found = text_matches(pattern, text);
        if found == negate {
            failures.push(if negate {
                format!("{name}: '{pattern}' was found")
            } else {
                format!("{name}: '{pattern}' was not found")
            });
        }
    }
    failures
}

/// Whether a text gate's pattern is valid: a `/.../` must compile.
pub fn validate_text(name: &str, gate: &Value) -> Result<(), String> {
    let patterns: Vec<&Value> = match gate {
        Value::Array(many) => many.iter().collect(),
        one => vec![one],
    };
    for pattern in patterns {
        let Some(pattern) = pattern.as_str() else {
            return Err(format!("{name} takes text or a list of texts."));
        };
        if let Some(regex) = as_regex(pattern) {
            // Placeholders are filled in, escaped, as the step runs; one stands for plain text here.
            Regex::new(&without_placeholders(regex)).map_err(|error| {
                let mut message = format!("{name} '{pattern}': {error}");
                if regex.contains("\\1")
                    || regex.contains("\\2")
                    || regex.contains("(?=")
                    || regex.contains("(?<")
                {
                    message.push_str(
                        " (Rust's regex has no backreferences or look-around; match the parts separately, or \
                         with a plain-text gate.)",
                    );
                }
                message
            })?;
        }
    }
    Ok(())
}

/// `text` with every `${...}` replaced by a letter, and `$${` (a literal) by `\$\{`.
fn without_placeholders(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(start) = rest.find('$') {
        out.push_str(&rest[..start]);
        let after = &rest[start..];
        if let Some(literal) = after.strip_prefix("$${") {
            out.push_str("\\$\\{");
            rest = literal;
        } else if let Some(body) = after.strip_prefix("${")
            && let Some(end) = body.find('}')
        {
            out.push('x');
            rest = &body[end + 1..];
        } else {
            out.push('$');
            rest = &after[1..];
        }
    }
    out.push_str(rest);
    out
}

fn as_regex(pattern: &str) -> Option<&str> {
    (pattern.len() > 2 && pattern.starts_with('/') && pattern.ends_with('/'))
        .then(|| &pattern[1..pattern.len() - 1])
}

/// Whether one text pattern matches: `/.../` as a multi-line regular expression, else a substring.
pub fn text_matches(pattern: &str, text: &str) -> bool {
    match as_regex(pattern) {
        Some(regex) => regex::RegexBuilder::new(regex)
            .multi_line(true)
            .build()
            .is_ok_and(|regex| regex.is_match(text)),
        None => text.contains(pattern),
    }
}

/// The last line of `text` that parses as a JSON object: a script's result line.
pub fn last_json_line(text: &str) -> Option<Value> {
    text.lines().rev().find_map(|line| {
        let line = line.trim();
        if !line.starts_with('{') {
            return None;
        }
        serde_json::from_str::<Value>(line).ok().filter(Value::is_object)
    })
}

fn same(actual: &Value, wanted: &Value) -> bool {
    match (actual, wanted) {
        (Value::Number(a), Value::Number(b)) => a.as_f64() == b.as_f64(),
        // A number a script printed as text still compares as the number.
        (Value::String(a), Value::Number(b)) => a.trim().parse::<f64>().ok() == b.as_f64(),
        _ => actual == wanted,
    }
}

fn number(value: Option<&Value>) -> Option<f64> {
    match value? {
        Value::Number(n) => n.as_f64(),
        Value::String(text) => text.trim().parse().ok(),
        _ => None,
    }
}

fn length(value: &Value) -> Option<usize> {
    match value {
        Value::Array(items) => Some(items.len()),
        Value::Object(map) => Some(map.len()),
        Value::String(text) => Some(text.chars().count()),
        _ => None,
    }
}

/// A value as a short piece of text, for a gate's message.
pub fn short(value: &Value) -> String {
    let text = value.to_string();
    if text.chars().count() > 80 {
        let cut: String = text.chars().take(77).collect();
        format!("{cut}...")
    } else {
        text
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn map(value: Value) -> Map<String, Value> {
        value.as_object().unwrap().clone()
    }

    #[test]
    fn a_plain_value_is_equality_and_numbers_compare_as_numbers() {
        let result = json!({"differ": 0, "verify": {"differ": 3}});
        assert!(check(&map(json!({"differ": 0})), &result).is_empty());
        assert!(check(&map(json!({"differ": 0.0})), &result).is_empty());
        let failed = check(&map(json!({"verify.differ": 0})), &result);
        assert_eq!(failed, vec!["verify.differ is 3, expected 0"]);
    }

    #[test]
    fn a_missing_path_fails_and_says_it_is_missing() {
        let failed = check(&map(json!({"walk.unreached": {"len": 0}})), &json!({}));
        assert_eq!(failed, vec!["walk.unreached is missing, expected len 0"]);
    }

    #[test]
    fn operators_hold_or_say_what_was_found() {
        let result = json!({"written": 12, "unreached": [1, 2], "state": "done", "note": "egress OK here"});
        assert!(check(&map(json!({"written": {"min": 1, "max": 20}})), &result).is_empty());
        assert!(check(&map(json!({"state": {"in": ["done", "ok"]}})), &result).is_empty());
        assert!(check(&map(json!({"note": {"contains": "egress OK"}})), &result).is_empty());
        assert!(check(&map(json!({"note": {"matches": "^egress \\w+"}})), &result).is_empty());
        assert!(check(&map(json!({"gone": {"exists": false}})), &result).is_empty());
        assert_eq!(
            check(&map(json!({"unreached": {"maxLen": 0}})), &result),
            vec!["unreached is of length 2, expected maxLen 0"]
        );
    }

    #[test]
    fn an_unknown_operator_is_caught_before_the_run() {
        assert!(
            validate("x", &json!({"min": 1, "mxa": 2}))
                .unwrap_err()
                .contains("'mxa' is not an operator")
        );
        assert!(validate("x", &json!({"matches": "("})).is_err());
        // Every key of a matcher object is an operator, so a misspelt one is caught; a whole object
        // is compared with eq.
        assert!(
            validate("x", &json!({"mni": 0}))
                .unwrap_err()
                .contains("'mni' is not an operator")
        );
        assert!(validate("x", &json!({"eq": {"a": 1}})).is_ok());
    }

    #[test]
    fn text_gates_take_substrings_and_slashed_regexes() {
        let out = "sa_blk egress OK 3/3\nlink: 0 missing appliances, 0 missing initiating\n";
        assert!(check_text("stdout", &json!(" egress OK "), out, false).is_empty());
        assert!(check_text("stdout", &json!(["/^link: 0 missing/", "egress"]), out, false).is_empty());
        assert_eq!(
            check_text("stdout", &json!("GAVE UP"), out, false),
            vec!["stdout: 'GAVE UP' was not found"]
        );
        assert_eq!(
            check_text("notStdout", &json!("egress"), out, true),
            vec!["notStdout: 'egress' was found"]
        );
    }

    #[test]
    fn a_scripts_result_is_its_last_json_object_line() {
        let out = "starting\n{\"partial\": true}\nmore text\n{\"ok\": true, \"differ\": 0}\ndone\n";
        assert_eq!(last_json_line(out), Some(json!({"ok": true, "differ": 0})));
        assert_eq!(last_json_line("no json here\n[1,2]\n"), None);
    }
}
