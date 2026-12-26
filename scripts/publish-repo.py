#!/usr/bin/env python3
"""Generate a complete Tachimanga / Mihon / Suwayomi extension store directory.

Outputs every store format supported across the Tachiyomi/Mihon/Tachimanga ecosystem:
  - index.pb        Gzipped protobuf v2 index (preferred by Tachimanga & Mihon)
  - index.json      Human-readable JSON v2 index
  - index.min.json  Legacy JSON index (compatible with older Tachiyomi/Tachimanga clients)
  - repo.json       Legacy repo descriptor pointing at index.pb with signing fingerprint
  - apk/<apk>       Signed Android APK extension
  - jar/<jar>       JVM JAR extension (direct compiled classes for Suwayomi/Tachimanga)
  - icon/<pkg>.png  Extension launcher icon

Usage:
  python3 scripts/publish-repo.py \\
    --apk build/outputs/apk/release/inkfold-extension-release.apk \\
    --jar build/outputs/jar/tachiyomi-all.inkfold-v1.6.2.jar \\
    --icon src/main/res/mipmap-xxxhdpi/ic_launcher.png \\
    --info build/source-info.properties \\
    --fingerprint <64-char sha256 hex> \\
    --base-url https://raw.githubusercontent.com/<user>/<repo>/repo \\
    --out store
"""
import argparse
import gzip
import json
import os
import shutil


def varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def field_varint(num: int, value: int) -> bytes:
    return varint((num << 3) | 0) + varint(value)


def field_bytes(num: int, value: bytes) -> bytes:
    return varint((num << 3) | 2) + varint(len(value)) + value


def field_str(num: int, value: str) -> bytes:
    return field_bytes(num, value.encode("utf-8"))


CONTENT_WARNING_SAFE = 1


def read_properties(path: str) -> dict[str, str]:
    props: dict[str, str] = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            props[k.strip()] = v.strip()
    return props


def build(args: argparse.Namespace) -> None:
    info = read_properties(args.info)
    pkg = info["packageName"]
    apk_name = info["apk"]
    jar_name = os.path.splitext(apk_name)[0] + ".jar"
    base = args.base_url.rstrip("/")
    source_id = int(info["sourceId"])
    version_code = int(info["versionCode"])

    apk_url = f"{base}/apk/{apk_name}"
    jar_url = f"{base}/jar/{jar_name}"
    icon_url = f"{base}/icon/{pkg}.png"

    repo_name = "Inkfold"
    badge = "INK"
    website = "https://mnim.app/manga"

    # v2 JSON index
    source = {
        "id": str(source_id),
        "name": info["name"],
        "language": info["lang"],
        "homeUrl": website,
    }
    extension = {
        "name": info["name"],
        "packageName": pkg,
        "resources": {
            "apkUrl": apk_url,
            "iconUrl": icon_url,
            "jarUrl": jar_url,
        },
        "extensionLib": info["extLib"],
        "versionCode": str(version_code),
        "versionName": info["versionName"],
        "contentWarning": "CONTENT_WARNING_SAFE",
        "sources": [source],
    }
    index = {
        "name": repo_name,
        "badgeLabel": badge,
        "signingKey": args.fingerprint,
        "contact": {"website": website, "discord": None},
        "extensionList": {"extensions": [extension]},
    }

    # v2 Protobuf index (gzipped)
    pb_source = (
        field_varint(1, source_id)
        + field_str(2, info["name"])
        + field_str(3, info["lang"])
        + field_str(4, website)
    )
    pb_resources = (
        field_str(1, apk_url)
        + field_str(2, icon_url)
        + field_str(501, jar_url)
    )
    pb_extension = (
        field_str(1, info["name"])
        + field_str(2, pkg)
        + field_bytes(3, pb_resources)
        + field_str(4, info["extLib"])
        + field_varint(5, version_code)
        + field_str(6, info["versionName"])
        + field_varint(7, CONTENT_WARNING_SAFE)
        + field_bytes(8, pb_source)
    )
    pb_index = (
        field_str(1, repo_name)
        + field_str(2, badge)
        + field_str(3, args.fingerprint)
        + field_bytes(4, field_str(1, website))
        + field_bytes(101, field_bytes(1, pb_extension))
    )

    # Legacy index.min.json & repo.json
    legacy = [
        {
            "name": f"Tachiyomi: {info['name']}",
            "pkg": pkg,
            "apk": apk_name,
            "lang": info["lang"],
            "code": version_code,
            "version": info["versionName"],
            "nsfw": 0,
            "sources": [
                {
                    "id": str(source_id),
                    "lang": info["lang"],
                    "name": info["name"],
                    "baseUrl": website,
                    "versionId": 1,
                }
            ],
        }
    ]
    repo_meta = {
        "index_v2": f"{base}/index.pb",
        "meta": {
            "name": repo_name,
            "shortName": badge,
            "website": website,
            "signingKeyFingerprint": args.fingerprint,
        },
    }

    out = args.out
    for d in ("apk", "jar", "icon"):
        os.makedirs(os.path.join(out, d), exist_ok=True)
    shutil.copyfile(args.apk, os.path.join(out, "apk", apk_name))
    shutil.copyfile(args.jar, os.path.join(out, "jar", jar_name))
    shutil.copyfile(args.icon, os.path.join(out, "icon", f"{pkg}.png"))

    with open(os.path.join(out, "index.min.json"), "w", encoding="utf-8") as f:
        json.dump(legacy, f, separators=(",", ":"))
    with open(os.path.join(out, "repo.json"), "w", encoding="utf-8") as f:
        json.dump(repo_meta, f, indent=2)
        f.write("\n")
    with open(os.path.join(out, "index.json"), "w", encoding="utf-8") as f:
        json.dump(index, f, indent=2)
        f.write("\n")
    with open(os.path.join(out, "index.pb"), "wb") as f:
        f.write(gzip.compress(pb_index, mtime=0))

    print(
        f"Store written to {out}: {apk_name}, {jar_name}, "
        f"sourceId={source_id}, fingerprint={args.fingerprint[:16]}..."
    )


def main() -> None:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--apk", required=True)
    parser.add_argument("--jar", required=True)
    parser.add_argument("--icon", required=True)
    parser.add_argument("--info", required=True)
    parser.add_argument(
        "--fingerprint",
        required=True,
        help="SHA-256 of the APK signing certificate (64 hex chars)",
    )
    parser.add_argument(
        "--base-url",
        required=True,
        help="Public base URL where the repo branch is hosted",
    )
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    fp = args.fingerprint.lower().replace(":", "")
    if len(fp) != 64 or any(c not in "0123456789abcdef" for c in fp):
        raise SystemExit("--fingerprint must be a 64-hex-digit SHA-256 digest")
    args.fingerprint = fp
    build(args)


if __name__ == "__main__":
    main()
