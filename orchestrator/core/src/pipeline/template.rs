//! `${...}` placeholders in a pipeline's steps.
//!
//! A placeholder names a value in the run's [`Scope`]: the foreach item under its own name, `item.*`
//! (an object item, or the per-item JSON file), `vars.*`, `steps.<id>.*` (an earlier step's outcome),
//! `pipeline.*` and `lease.*`. A dotted path walks into objects; a number walks into an array.
//!
//! Why `${...}` and not `{...}`: step arguments carry Minecraft commands, and NBT is all braces.
//! `$${` writes a literal `${`.
//!
//! A string that is exactly one placeholder takes the value's JSON type, so `"count": "${item.n}"`
//! sends a number. Anywhere else the value is spliced in as text.

use serde_json::{Map, Value};

/// What placeholders can name. In Java terms, a read-only map of roots to JSON trees.
#[derive(Debug, Default, Clone)]
pub struct Scope {
    roots: Map<String, Value>,
}

impl Scope {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn set(&mut self, root: &str, value: Value) {
        self.roots.insert(root.to_string(), value);
    }

    pub fn get(&self, root: &str) -> Option<&Value> {
        self.roots.get(root)
    }

    /// Adds one entry under an object root, making the root if needed.
    pub fn set_in(&mut self, root: &str, key: &str, value: Value) {
        let entry = self
            .roots
            .entry(root.to_string())
            .or_insert_with(|| Value::Object(Map::new()));
        if !entry.is_object() {
            *entry = Value::Object(Map::new());
        }
        entry
            .as_object_mut()
            .expect("made an object just above")
            .insert(key.to_string(), value);
    }

    /// The value a dotted path names, or why it names nothing.
    pub fn lookup(&self, path: &str) -> Result<Value, String> {
        let path = path.trim();
        let mut parts = path.split('.');
        let root = parts.next().unwrap_or("");
        let Some(mut value) = self.roots.get(root) else {
            let mut known: Vec<&str> = self.roots.keys().map(String::as_str).collect();
            known.sort_unstable();
            return Err(format!(
                "'${{{path}}}' names '{root}', which is not defined here. Defined: {}.",
                known.join(", ")
            ));
        };
        let mut walked = root.to_string();
        for part in parts {
            let next = match value {
                Value::Object(map) => map.get(part),
                Value::Array(items) => part.parse::<usize>().ok().and_then(|index| items.get(index)),
                _ => None,
            };
            let Some(next) = next else {
                return Err(format!("'${{{path}}}': {walked} has no '{part}'."));
            };
            value = next;
            walked.push('.');
            walked.push_str(part);
        }
        Ok(value.clone())
    }
}

/// Every placeholder in `text`, in order. Used by the dry run to check a step before it runs.
pub fn placeholders(text: &str) -> Vec<String> {
    let mut found = Vec::new();
    let mut rest = text;
    while let Some(start) = rest.find("${") {
        if start > 0 && rest.as_bytes()[start - 1] == b'$' {
            rest = &rest[start + 2..];
            continue;
        }
        let after = &rest[start + 2..];
        match after.find('}') {
            Some(end) => {
                found.push(after[..end].trim().to_string());
                rest = &after[end + 1..];
            }
            None => break,
        }
    }
    found
}

/// Replaces every placeholder in a string.
pub fn expand_str(text: &str, scope: &Scope) -> Result<Value, String> {
    // Exactly one placeholder: keep its type.
    let trimmed = text.trim();
    if trimmed.starts_with("${")
        && trimmed.ends_with('}')
        && trimmed.matches("${").count() == 1
        && trimmed[2..].find('}') == Some(trimmed.len() - 3)
        && trimmed == text
    {
        return scope.lookup(&trimmed[2..trimmed.len() - 1]);
    }
    splice(text, scope, |value| value.to_string()).map(Value::String)
}

/// A text gate's pattern with its placeholders filled in (#245). Inside a `/regex/` each value is
/// escaped, so a pid with a '.' or a '+' in it matches itself and not a pattern.
pub fn expand_pattern(pattern: &str, scope: &Scope) -> Result<String, String> {
    let is_regex = pattern.len() > 2 && pattern.starts_with('/') && pattern.ends_with('/');
    if is_regex {
        splice(pattern, scope, regex::escape)
    } else {
        splice(pattern, scope, |value| value.to_string())
    }
}

/// Replaces every placeholder in `text` with its value as text, passed through `escape`.
fn splice(text: &str, scope: &Scope, escape: impl Fn(&str) -> String) -> Result<String, String> {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    loop {
        let Some(start) = rest.find('$') else {
            out.push_str(rest);
            break;
        };
        out.push_str(&rest[..start]);
        let after = &rest[start..];
        if let Some(literal) = after.strip_prefix("$${") {
            out.push_str("${");
            rest = literal;
        } else if let Some(body) = after.strip_prefix("${") {
            let Some(end) = body.find('}') else {
                return Err(format!("'{text}' has a '${{' with no closing '}}'."));
            };
            match scope.lookup(&body[..end])? {
                Value::String(value) => out.push_str(&escape(&value)),
                Value::Null => {}
                other => out.push_str(&escape(&other.to_string())),
            }
            rest = &body[end + 1..];
        } else {
            out.push('$');
            rest = &after[1..];
        }
    }
    Ok(out)
}

/// Replaces placeholders throughout a JSON value: in strings, and in object keys.
pub fn expand(value: &Value, scope: &Scope) -> Result<Value, String> {
    Ok(match value {
        Value::String(text) => expand_str(text, scope)?,
        Value::Array(items) => Value::Array(
            items
                .iter()
                .map(|item| expand(item, scope))
                .collect::<Result<_, _>>()?,
        ),
        Value::Object(map) => {
            let mut out = Map::new();
            for (key, item) in map {
                let key = match expand_str(key, scope)? {
                    Value::String(key) => key,
                    other => other.to_string(),
                };
                out.insert(key, expand(item, scope)?);
            }
            Value::Object(out)
        }
        other => other.clone(),
    })
}

/// A placeholder-expanded string, as text whatever the value's type.
pub fn expand_text(text: &str, scope: &Scope) -> Result<String, String> {
    Ok(match expand_str(text, scope)? {
        Value::String(text) => text,
        Value::Null => String::new(),
        other => other.to_string(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn scope() -> Scope {
        let mut scope = Scope::new();
        scope.set("pid", json!("sa_blk_06_15_p1w"));
        scope.set("item", json!({"box": [1, 2, 3], "n": 4, "name": "wing"}));
        scope.set("vars", json!({"target": "sa-commercial"}));
        scope
    }

    #[test]
    fn a_placeholder_in_text_is_spliced_in() {
        let value = expand_str("out/${pid}/B.ops.txt", &scope()).unwrap();
        assert_eq!(value, json!("out/sa_blk_06_15_p1w/B.ops.txt"));
    }

    #[test]
    fn a_string_that_is_only_a_placeholder_keeps_the_values_type() {
        assert_eq!(expand_str("${item.n}", &scope()).unwrap(), json!(4));
        assert_eq!(expand_str("${item.box}", &scope()).unwrap(), json!([1, 2, 3]));
        assert_eq!(expand_str("${item.box.1}", &scope()).unwrap(), json!(2));
    }

    #[test]
    fn nbt_braces_are_left_alone() {
        let text = "setblock 1 2 3 csm:sign 0 replace {Text1:\"a\"}";
        assert_eq!(expand_str(text, &scope()).unwrap(), json!(text));
    }

    #[test]
    fn a_doubled_dollar_writes_a_literal_placeholder() {
        assert_eq!(
            expand_str("cost $${x} and $5", &scope()).unwrap(),
            json!("cost ${x} and $5")
        );
    }

    #[test]
    fn an_unknown_name_says_what_is_defined() {
        let error = expand_str("${pdi}", &scope()).unwrap_err();
        assert!(
            error.contains("'pdi'") && error.contains("item, pid, vars"),
            "{error}"
        );
        let error = expand_str("${item.missing}", &scope()).unwrap_err();
        assert!(error.contains("item has no 'missing'"), "{error}");
    }

    #[test]
    fn objects_and_arrays_are_expanded_throughout() {
        let value = expand(
            &json!({"target": "${vars.target}/${pid}", "box": "${item.box}"}),
            &scope(),
        )
        .unwrap();
        assert_eq!(
            value,
            json!({"target": "sa-commercial/sa_blk_06_15_p1w", "box": [1, 2, 3]})
        );
    }

    #[test]
    fn placeholders_are_listed_for_checking() {
        assert_eq!(placeholders("a ${pid} b $${x} ${item.n}"), vec!["pid", "item.n"]);
    }
}
