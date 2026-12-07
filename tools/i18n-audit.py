#!/usr/bin/env python3
import re
import os
import sys

RES_ROOT = os.path.join("app", "src", "main", "res")

def parse_strings(path):
    keys = {}
    try:
        with open(path, "r", encoding="utf-8") as f:
            for line in f:
                m = re.search(r'<string name="([^"]+)">(.*?)</string>', line)
                if m:
                    keys[m.group(1)] = m.group(2)
    except FileNotFoundError:
        return keys
    return keys

def main():
    base_path = os.path.join(RES_ROOT, "values", "strings.xml")
    base = parse_strings(base_path)
    base_keys = set(base.keys())

    for entry in sorted(os.listdir(RES_ROOT)):
        if not entry.startswith("values") or entry == "values":
            continue
        dirpath = os.path.join(RES_ROOT, entry)
        if not os.path.isdir(dirpath):
            continue
        strings_path = os.path.join(dirpath, "strings.xml")
        if not os.path.exists(strings_path):
            continue
        localized = parse_strings(strings_path)
        locale = entry[len("values"):]
        if locale.startswith("-"):
            locale = locale[1:]
        if not locale:
            locale = "default"
        for key, val in localized.items():
            if key not in base_keys:
                print(f"MISSING_KEY: section locale={locale} missing in base: {key}")
            if val.strip() == "":
                print(f"empty value for key: {key}")
    return 0

if __name__ == "__main__":
    sys.exit(main())
