use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Alias → canonical spelling. Applied after ASR / before or inside cleanup.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Dictionary {
    /// Lowercased source → replacement (preserves replacement casing).
    pub entries: BTreeMap<String, String>,
}

impl Dictionary {
    pub fn from_pairs(
        pairs: impl IntoIterator<Item = (impl Into<String>, impl Into<String>)>,
    ) -> Self {
        let mut entries = BTreeMap::new();
        for (k, v) in pairs {
            entries.insert(k.into().to_lowercase(), v.into());
        }
        Self { entries }
    }

    pub fn apply(&self, text: &str) -> String {
        text.split_whitespace()
            .map(|word| {
                let key = word.to_lowercase();
                self.entries
                    .get(&key)
                    .cloned()
                    .unwrap_or_else(|| word.to_string())
            })
            .collect::<Vec<_>>()
            .join(" ")
    }

    pub fn suggest_candidate(raw: &str, expected: &str) -> Option<(String, String)> {
        let r: Vec<_> = raw.split_whitespace().collect();
        let e: Vec<_> = expected.split_whitespace().collect();
        if r.len() != e.len() || r.is_empty() {
            return None;
        }
        let mut diffs = Vec::new();
        for (a, b) in r.iter().zip(e.iter()) {
            if !a.eq_ignore_ascii_case(b) {
                diffs.push(((*a).to_string(), (*b).to_string()));
            }
        }
        if diffs.len() == 1 {
            Some(diffs.remove(0))
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn replaces_aliases() {
        let d = Dictionary::from_pairs([("rogue", "rogo"), ("studioo", "Studio")]);
        assert_eq!(
            d.apply("push to rogue from studioo"),
            "push to rogo from Studio"
        );
    }

    #[test]
    fn candidate_from_single_diff() {
        let c = Dictionary::suggest_candidate("push to rogue", "push to rogo");
        assert_eq!(c, Some(("rogue".into(), "rogo".into())));
    }
}
