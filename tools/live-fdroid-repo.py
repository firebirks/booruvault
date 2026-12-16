#!/usr/bin/env python3
"""Takes the project's F-Droid repository back from its site, to be deployed again as it is.

    live-fdroid-repo.py <repository URL> <its key's SHA-256> <version expected> <folder>

GitHub Pages replaces a site whole: deploying the pages alone would take the repository away. So
the Site workflow puts back the files the last release deployed, read from the site itself. It
holds no key, and needs none: the indexes are kept as they were signed. Nothing is taken on trust
from what the site answers. The three signed indexes must carry the repository's own key and name
the loose files beside them, every APK and icon must have the SHA-256 the index gives, all must be
of one run, and the version must be the one expected. Anything else ends it, with nothing to deploy.
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

# The signed indexes, and the loose file each holds a copy of.
JARS = {"entry.jar": "entry.json", "index-v1.jar": "index-v1.json", "index.jar": "index.xml"}
PAGE = ["index.html", "index.css", "index.png"]


def stop(why):
    sys.exit(f"live-fdroid-repo: {why}")


class Repo:
    def __init__(self, base, folder):
        self.base, self.folder = base.rstrip("/"), folder
        # A release may have deployed minutes ago: an address never asked for is in no cache.
        self.fresh = f"?fresh={time.time_ns()}"

    def path(self, name):
        path = os.path.normpath(os.path.join(self.folder, name))
        if not path.startswith(os.path.normpath(self.folder) + os.sep):
            stop(f"{name} would be written outside the folder")
        return path

    def read(self, name):
        with open(self.path(name), "rb") as f:
            return f.read()

    def take(self, name, sha256=None, optional=False):
        """Downloads one file; False only when it is optional and the site has none."""
        url = f"{self.base}/{urllib.parse.quote(name, safe='/=')}{self.fresh}"
        for attempt in range(4):
            digest = hashlib.sha256()
            os.makedirs(os.path.dirname(self.path(name)), exist_ok=True)
            try:
                with urllib.request.urlopen(url, timeout=120) as answer, open(self.path(name), "wb") as out:
                    while block := answer.read(1 << 20):
                        digest.update(block)
                        out.write(block)
                break
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    if optional:
                        return False
                    stop(f"{name} is not on the site")
                problem = e
            except OSError as e:
                problem = e
            if attempt == 3:
                stop(f"{name} could not be read: {problem}")
            time.sleep(5 * (attempt + 1))
        if sha256 and digest.hexdigest() != sha256:
            stop(f"{name} is not the file the index names")
        return True


def check_signature(path, key):
    """That every entry of the jar is signed, and by the repository's key."""
    name, options = os.path.basename(path), []
    if name != "entry.jar":
        # fdroidserver signs the indexes of older clients with SHA-1, which Java takes for no
        # signature at all. They are read as those clients read them; what today's clients
        # read is held to Java's own rules.
        rules = path + ".rules"
        with open(rules, "w") as f:
            f.write("jdk.jar.disabledAlgorithms=\njdk.certpath.disabledAlgorithms=\n")
        options = [f"-J-Djava.security.properties={rules}"]
    run = lambda *command: subprocess.run(command, capture_output=True, text=True, env={**os.environ, "LC_ALL": "C"}).stdout
    verified = run("jarsigner", *options, "-verify", path)
    printed = run("keytool", *options, "-printcert", "-jarfile", path)
    if options:
        os.remove(rules)
    if "jar verified." not in verified or "unsigned entries" in verified:
        stop(f"the signature of {name} does not hold")
    keys = {k.replace(":", "").upper() for k in re.findall(r"SHA256: ([0-9A-Fa-f:]{95})", printed)}
    if keys != {key.upper()}:
        stop(f"{name} is signed with another key: {sorted(keys)}")


def named(index):
    """Every file an index of version 2 names, with its SHA-256."""
    if isinstance(index, dict):
        if isinstance(index.get("name"), str) and "sha256" in index:
            yield index["name"].lstrip("/"), index["sha256"]
        for value in index.values():
            yield from named(value)
    elif isinstance(index, list):
        for value in index:
            yield from named(value)


def main(base, key, version, folder):
    if os.path.exists(folder) and os.listdir(folder):
        stop(f"{folder} is not empty")
    repo = Repo(base, folder)
    for jar, loose in JARS.items():
        repo.take(jar)
        check_signature(repo.path(jar), key)
        repo.take(loose)
        with zipfile.ZipFile(repo.path(jar)) as z:
            if z.read(loose) != repo.read(loose):
                stop(f"{loose} is not the one {jar} signs")

    entry = json.loads(repo.read("entry.json"))
    old = json.loads(repo.read("index-v1.json"))["repo"]["timestamp"]
    oldest = re.search(rb'<repo [^>]*timestamp="(\d+)"', repo.read("index.xml"))
    if old != entry["timestamp"] or not oldest or int(oldest[1]) != entry["timestamp"] // 1000:
        stop("the indexes are not of one run: a release may be reaching the site right now")

    repo.take(entry["index"]["name"].lstrip("/"), entry["index"]["sha256"])
    index = json.loads(repo.read(entry["index"]["name"].lstrip("/")))
    versions = {v["manifest"]["versionName"] for p in index["packages"].values() for v in p["versions"].values()}
    if versions != {version}:
        stop(f"the site's repository has {sorted(versions)}, not {version}, the latest release")

    files = dict(named(index))
    files.update(named(entry.get("diffs", {})))
    for name, sha256 in sorted(files.items()):
        repo.take(name, sha256)
        # fdroidserver leaves an icon under its plain name too, beside the one named by its hash.
        plain = re.sub(r"/icon_[^/]+=\.png$", "/icon.png", name)
        if plain != name:
            repo.take(plain, sha256, optional=True)
    for name in PAGE:
        repo.take(name)
    total = sum(os.path.getsize(os.path.join(d, f)) for d, _, names in os.walk(folder) for f in names)
    print(f"the repository of {version}, as signed at {entry['timestamp']}: {total} bytes")


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit(__doc__)
    main(*sys.argv[1:])
