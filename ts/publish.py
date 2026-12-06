#!/usr/bin/env python3
"""Publish the TypeScript library of Accur8 Encode, @accur8/encode, to locus, accur8's artifact repository.

    nix develop --command ts/publish.py --release  build, test, pack and upload a release
    nix develop --command ts/publish.py            the same, as a snapshot
    nix develop --command ts/publish.py --dry-run  everything but the upload

What is uploaded is the tarball `npm pack` makes, by HTTP PUT with basic auth, to the place the
npm registry keeps a package's tarballs:

    npm/@accur8/encode/-/accur8-encode-<version>.tgz

locus answers the package's document, which `npm install` asks a registry for, from the
tarballs that are there (locus-go README, "npm packages"). So a project names locus as the
registry of the scope in its .npmrc and installs by name:

    @accur8:registry=<repo_url>/npm/
    npm install @accur8/encode

Nothing but the tarball is written, once: locus refuses a second write of a path, and
`npm publish`, which sends the document, does not work against it.

A release is what a project depends on. locus keeps a release for good and culls a snapshot
after 60 days, and a project's lock file names the tarball's address. A release goes to the
`releases` repository of ~/.a8/repo.properties (releases_url, releases_user,
releases_password); a snapshot to the `repo` repository, which writes to snapshots. Both are
read through repo_url. The addresses and credentials are nowhere in this repository.

The version carries the commit the package was built from, 0.1.0-<commit>, so a build is never
published again under the same version, and a tree with changes that are not committed is
refused. (npm refuses the underscore in the Scala library's version form.)

This is the mesh repository's ts/publish.py, for this package. Publishing to the npm registry
is TASK-20261206-encode-public-releases-npm-maven.
"""
import json
import shutil
import subprocess
import sys
import urllib.error
import urllib.request
from base64 import b64encode
from pathlib import Path

ts = Path(__file__).resolve().parent
repo = ts.parent


def run(*cmd, cwd=ts):
    return subprocess.run(cmd, cwd=cwd, check=True, text=True, capture_output=True).stdout.strip()


def repo_properties():
    path = Path.home() / ".a8" / "repo.properties"
    if not path.exists():
        sys.exit(f"ERROR: {path} does not exist: this machine cannot publish to locus")
    props = {}
    for line in path.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            props[k.strip()] = v.strip()
    return props, path


def repo_config(props, path, prefix):
    """The url and the Authorization header of one repository of repo.properties."""
    missing = [f"{prefix}_{k}" for k in ("url", "user", "password") if not props.get(f"{prefix}_{k}")]
    if missing:
        sys.exit(f"ERROR: {', '.join(missing)} must be set in {path}")
    auth = b64encode(f"{props[prefix + '_user']}:{props[prefix + '_password']}".encode()).decode("ascii")
    return props[f"{prefix}_url"].rstrip("/"), f"Basic {auth}"


def main():
    dry = "--dry-run" in sys.argv[1:]
    release = "--release" in sys.argv[1:]
    if run("git", "status", "--porcelain", cwd=repo):
        sys.exit("ERROR: the tree has changes that are not committed: a published version names a commit")
    sha = run("git", "rev-parse", "--short=10", "HEAD", cwd=repo)
    package = json.loads((ts / "package.json").read_text())
    version = f"{package['version']}-{sha}"

    print(f"@accur8/encode {version}: installing, building and testing")
    subprocess.run(["npm", "ci", "--no-audit", "--no-fund"], cwd=ts, check=True, stdout=subprocess.DEVNULL)
    subprocess.run(["npm", "test"], cwd=ts, check=True, stdout=subprocess.DEVNULL)

    # The package as published: the compiled source, the README and the LICENSE of the repository,
    # under the stamped version.
    stage = ts / "dist" / "package"
    shutil.rmtree(stage, ignore_errors=True)
    shutil.copytree(ts / "dist" / "src", stage / "dist" / "src")
    shutil.copy(repo / "README.md", stage / "README.md")
    shutil.copy(repo / "LICENSE", stage / "LICENSE")
    package["version"] = version
    for key in ("scripts", "devDependencies"):
        package.pop(key, None)
    (stage / "package.json").write_text(json.dumps(package, indent=2) + "\n")
    tarball = stage / run("npm", "pack", "--silent", cwd=stage).splitlines()[-1]
    print(f"packed {tarball.name}, {tarball.stat().st_size} bytes")

    if dry:
        kind = "release" if release else "snapshot"
        print(f"dry run: not uploaded. As a {kind} the tarball would go to npm/@accur8/encode/-/{tarball.name}")
        return
    props, props_path = repo_properties()
    # A snapshot is written through `repo`, a release to `releases`.
    write_base, write_auth = repo_config(props, props_path, "releases" if release else "repo")
    path = f"npm/@accur8/encode/-/{tarball.name}"
    kind = "release" if release else "snapshot"
    req = urllib.request.Request(f"{write_base}/{path}", data=tarball.read_bytes(), method="PUT")
    req.add_header("Authorization", write_auth)
    req.add_header("Content-Type", "application/octet-stream")
    try:
        with urllib.request.urlopen(req) as response:
            if response.status not in (200, 201):
                sys.exit(f"ERROR: the upload answered {response.status}")
    except urllib.error.HTTPError as e:
        sys.exit(f"ERROR: the upload failed: {e.code} {e.reason}")
    print(f"published to locus as a {kind}: {path}")
    print(f"a project installs it with: npm install @accur8/encode@{version}   (.npmrc: @accur8:registry=<repo_url>/npm/)")
    if not release:
        print("a snapshot is culled after 60 days: publish with --release what a project depends on")


if __name__ == "__main__":
    main()
