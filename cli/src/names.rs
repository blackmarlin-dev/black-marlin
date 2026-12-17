//! Name conversions between what people type (`user-service`) and Java conventions.

/// Splits `user-service`, `user_service`, `UserService` or `userService` into lowercase words.
pub fn words(input: &str) -> Vec<String> {
    let mut words = Vec::new();
    let mut current = String::new();
    let chars: Vec<char> = input.chars().collect();
    for (i, &c) in chars.iter().enumerate() {
        if c == '-' || c == '_' || c == ' ' || c == '.' || c == '/' {
            if !current.is_empty() {
                words.push(std::mem::take(&mut current));
            }
            continue;
        }
        let boundary = c.is_uppercase()
            && !current.is_empty()
            && (chars[i - 1].is_lowercase() || chars.get(i + 1).is_some_and(|n| n.is_lowercase()));
        if boundary {
            words.push(std::mem::take(&mut current));
        }
        current.extend(c.to_lowercase());
    }
    if !current.is_empty() {
        words.push(current);
    }
    words
}

/// `user-service` -> `UserService`.
pub fn pascal(input: &str) -> String {
    words(input)
        .iter()
        .map(|w| {
            let mut c = w.chars();
            match c.next() {
                Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
                None => String::new(),
            }
        })
        .collect()
}

/// `user-service` -> `user-service` (lowercase, hyphenated), for URL paths.
pub fn kebab(input: &str) -> String {
    words(input).join("-")
}

/// `user-service` -> `user_service`, for SQL names.
pub fn snake(input: &str) -> String {
    words(input).join("_")
}

/// `user-service` -> `userservice`: Java packages can't contain hyphens.
pub fn package_segment(input: &str) -> String {
    let segment: String = words(input).concat().chars().filter(|c| c.is_ascii_alphanumeric()).collect();
    if segment.chars().next().is_some_and(|c| c.is_ascii_digit()) {
        format!("_{segment}")
    } else {
        segment
    }
}

/// `customers` -> `customer`, `categories` -> `category`, `addresses` -> `address`.
pub fn singular(input: &str) -> String {
    let w = words(input);
    let Some(last) = w.last() else { return String::new() };
    let single = if let Some(stem) = last.strip_suffix("ies") {
        format!("{stem}y")
    } else if last.ends_with("sses") || last.ends_with("shes") || last.ends_with("ches") || last.ends_with("xes") {
        last[..last.len() - 2].to_string()
    } else if last.ends_with('s') && !last.ends_with("ss") {
        last[..last.len() - 1].to_string()
    } else {
        last.clone()
    };
    let mut out = w[..w.len() - 1].to_vec();
    out.push(single);
    out.join("-")
}

/// `customer` -> `customers`.
pub fn plural(input: &str) -> String {
    let w = words(input);
    let Some(last) = w.last() else { return String::new() };
    let many = if last.ends_with('y') && !last.ends_with("ay") && !last.ends_with("ey") && !last.ends_with("oy") {
        format!("{}ies", &last[..last.len() - 1])
    } else if last.ends_with('s') || last.ends_with("sh") || last.ends_with("ch") || last.ends_with('x') {
        format!("{last}es")
    } else {
        format!("{last}s")
    };
    let mut out = w[..w.len() - 1].to_vec();
    out.push(many);
    out.join("-")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_names() {
        assert_eq!(pascal("user-service"), "UserService");
        assert_eq!(pascal("UserService"), "UserService");
        assert_eq!(package_segment("user-service"), "userservice");
        assert_eq!(snake("createUsers"), "create_users");
        assert_eq!(singular("customers"), "customer");
        assert_eq!(singular("categories"), "category");
        assert_eq!(plural("category"), "categories");
        assert_eq!(kebab("HTTPServer"), "http-server");
    }
}
