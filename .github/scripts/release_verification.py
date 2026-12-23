#!/usr/bin/env python3
"""Bind a retryable verification job to the draft and files produced by publication."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path


def output(*args: str) -> str:
    return subprocess.check_output(args, text=True).strip()


def run(*args: str) -> None:
    subprocess.run(args, check=True)


def bundle_digest(files: dict[str, str]) -> str:
    # Bind every filename and byte, including manifests and detached signatures.
    if len(files) != 14:
        raise ValueError("Expected exactly 14 signed release assets")
    return hashlib.sha256(json.dumps(files, sort_keys=True).encode()).hexdigest()


def file_digest(path: Path) -> str:
    return "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()


def local_digest(directory: Path) -> str:
    return bundle_digest({path.name: file_digest(path) for path in directory.iterdir()})


def record(tag: str) -> None:
    draft = json.loads(output("gh", "release", "view", tag, "--json", "databaseId,isDraft,tagName"))
    if not draft["isDraft"] or draft["tagName"] != tag:
        raise ValueError(f"Expected a draft for {tag}")
    digest = local_digest(Path("target/release-assets"))
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as outputs:
        print(f"draft_id={draft['databaseId']}", file=outputs)
        print(f"bundle_sha256={digest}", file=outputs)


def check_draft(endpoint: str, tag: str, expected_digest: str) -> None:
    draft = json.loads(output("gh", "api", endpoint))
    if not draft["draft"] or draft["prerelease"] or draft["tag_name"] != tag:
        raise ValueError(f"Expected the original stable release draft for {tag}")
    assets = draft["assets"]
    if len(assets) != 14 or any(asset["state"] != "uploaded" for asset in assets):
        raise ValueError("Draft upload is incomplete or has unexpected files")
    if bundle_digest({asset["name"]: asset["digest"] for asset in assets}) != expected_digest:
        raise ValueError("Draft assets differ from the signed bundle")


def check_source(tag: str, commit: str) -> None:
    tagged_commit = output("git", "rev-parse", f"refs/tags/{tag}^{{}}")
    if output("git", "rev-parse", "HEAD") != commit or tagged_commit != commit:
        raise ValueError(f"Release checkout and signed tag must both point to {commit}")
    # The shared release-publication lock is held from checkout through promotion.
    # An old retry may acquire it after a newer version has already been published.
    tags = output("git", "tag", "--list", "v*", "--sort=-v:refname").splitlines()
    latest = next((name for name in tags if re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", name)), None)
    if latest != tag:
        raise ValueError(f"Refusing to promote {tag} over {latest}")
    run("bash", ".github/scripts/verify-release-source.sh")


def verify_attestations(repo: str, commit: str, version: str, assets: Path, central: Path) -> None:
    cli = assets / f"crap-java-{version}.jar"
    if file_digest(cli) != file_digest(central / f"crap-java-cli-{version}.jar"):
        raise ValueError("GitHub and Maven Central CLI binaries differ")
    for module in ("cli", "core", "maven-plugin", "gradle-plugin"):
        subject = cli if module == "cli" else central / f"crap-java-{module}-{version}.jar"
        command = (
            "gh", "attestation", "verify", str(subject), "--repo", repo,
            "--signer-workflow", f"{repo}/.github/workflows/release.yml", "--source-digest", commit,
        )
        run(*command)
        run(*command, "--predicate-type", "https://cyclonedx.org/bom")


def verify(tag: str, root: Path) -> None:
    repo = os.environ["GITHUB_REPOSITORY"]
    commit = os.environ["RELEASE_COMMIT"]
    version = os.environ["RELEASE_VERSION"]
    digest = os.environ["RELEASE_BUNDLE_SHA256"]
    endpoint = f"repos/{repo}/releases/{int(os.environ['RELEASE_DRAFT_ID'])}"
    if tag != f"v{version}" or commit != os.environ["GITHUB_SHA"]:
        raise ValueError("Release metadata does not match the original workflow run")
    check_source(tag, commit)
    check_draft(endpoint, tag, digest)

    # The source check above pins the public key fingerprint. No private key is needed.
    home = root / "gnupg"
    home.mkdir(mode=0o700)
    os.environ["GNUPGHOME"] = str(home)
    os.environ["SOURCE_DATE_EPOCH"] = output("git", "show", "-s", "--format=%ct", commit)
    run("gpg", "--batch", "--import", ".github/release-signing-key.asc")
    assets = root / "assets"
    central = root / "central"
    run("gh", "release", "download", tag, "--dir", str(assets))
    if local_digest(assets) != digest:
        raise ValueError("Downloaded files differ from the signed bundle")
    run("bash", ".github/scripts/verify-release-assets.sh", str(assets), version)
    run("bash", ".github/scripts/verify-publication.sh", version, str(central))
    verify_attestations(repo, commit, version, assets, central)

    # Recheck after the propagation wait and promote only the original numeric ID.
    check_draft(endpoint, tag, digest)
    run("gh", "api", "--silent", "--method", "PATCH", endpoint, "-F", "draft=false", "-f", "make_latest=true")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("record", "verify"))
    args = parser.parse_args()
    tag = os.environ["RELEASE_TAG"]
    if args.operation == "record":
        record(tag)
    else:
        with tempfile.TemporaryDirectory() as directory:
            verify(tag, Path(directory))


if __name__ == "__main__":
    main()
