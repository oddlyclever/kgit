#!/usr/bin/env python3
"""Writes the repositories kgit's tests read, with the installed git, and git's own answers about them.

Everything git makes depends on its content alone, so dates and people are fixed and the same script gives the same
object ids anywhere. How git packs objects may change between its versions, and it names the files of a reftable at
random; the tests hold whatever it chose.

    python3 kgit/core/fixtures/make-fixtures.py

Writes src/commonTest/kotlin/com/oddlyclever/kgit/fixtures. Needs git 2.48 or later, for a worktree's relative paths.
"""
import base64, os, pathlib, random, re, shutil, struct, subprocess, sys, tempfile

OUT = pathlib.Path(__file__).resolve().parent.parent / "src/commonTest/kotlin/com/oddlyclever/kgit/fixtures"
WORK = pathlib.Path(tempfile.mkdtemp(prefix="kgit-"))
START = 1_700_000_000

ENV = {
    "PATH": os.environ["PATH"], "HOME": str(WORK), "TZ": "UTC", "LC_ALL": "C",
    "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_ALLOW_PROTOCOL": "file",
    "GIT_AUTHOR_NAME": "A. Author", "GIT_AUTHOR_EMAIL": "author@example.com",
    "GIT_COMMITTER_NAME": "C. Committer", "GIT_COMMITTER_EMAIL": "committer@example.com",
}


class Repo:
    def __init__(self, path):
        self.path = pathlib.Path(path)
        self.now = START
        self.env = dict(ENV)

    def git(self, *args, raw=False, input=None, **env):
        dates = {"GIT_AUTHOR_DATE": f"{self.now} +0000", "GIT_COMMITTER_DATE": f"{self.now} +0000"}
        done = subprocess.run(["git", *args], cwd=self.path, env={**self.env, **dates, **env}, input=input, capture_output=True)
        if done.returncode:
            sys.exit(f"git {' '.join(args)}: {done.stderr.decode()}")
        return done.stdout if raw else done.stdout.decode().strip()

    def write(self, name, content, executable=False):
        file = self.path / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(content if isinstance(content, bytes) else content.encode())
        file.chmod(0o755 if executable else 0o644)

    def commit(self, message, after=3600, **env):
        self.now += after
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "--allow-empty-message", "-m", message, **env)
        return self.git("rev-parse", "HEAD")


def new(name, *args):
    path = WORK / name
    path.mkdir(parents=True)
    repo = Repo(path)
    repo.git("init", "-q", "-b", "main", *(args or ("--object-format=sha1", "--ref-format=files")))
    return repo


def guide(changes):
    """A text long enough that its versions are worth storing as deltas."""
    lines = [f"{i}. The {['quick', 'slow', 'tall', 'small'][i % 4]} one goes {['north', 'east', 'south'][i % 3]} at {i * 37 % 24}:00." for i in range(1, 161)]
    for line, text in changes.items():
        lines[line] = text
    return "\n".join(lines) + "\n"


def everyday():
    repo = new("everyday")
    repo.write("README.md", "# Everyday\n")
    repo.write("src/main.c", "int main(void) { return 0; }\n")
    repo.write("docs/guide.txt", guide({}))
    repo.commit("Begin\n\nWith a body,\nover two lines.")
    repo.write("docs/guide.txt", guide({10: "changed"}))
    repo.write("run.sh", "#!/bin/sh\necho run\n", executable=True)
    (repo.path / "link").symlink_to("docs/guide.txt")
    second = repo.commit("Add a script and a link")
    repo.git("tag", "light")

    repo.git("checkout", "-q", "-b", "feature/deep")
    repo.write("src/main.c", "int main(void) { return 1; }\n")
    repo.commit("Return one", after=3600)
    repo.write("src/util/deep/leaf.txt", "leaf\n")
    repo.commit("Add a leaf", after=3600)
    repo.git("checkout", "-q", "main")
    repo.now = START + 3 * 3600
    # The same moment as "Add a leaf": of two commits with one date, git gives the one it came to first.
    repo.write("docs/guide.txt", guide({10: "changed", 100: "changed as well"}))
    repo.commit("Change the guide", after=3600)
    repo.now += 3600
    repo.git("merge", "-q", "--no-ff", "-m", "Merge the feature", "feature/deep")

    repo.git("config", "i18n.commitEncoding", "ISO-8859-1")
    repo.write("naïve café.txt", "accents\n")
    repo.now += 3600
    repo.git("add", "-A")
    repo.git("commit", "-q", "-F", "-", input="Garçon, the café\n\nEncoded as Latin-1.\n".encode("latin-1"),
             GIT_AUTHOR_NAME=os.fsdecode(b"Ren\xe9"), GIT_AUTHOR_EMAIL="rene@example.com", GIT_AUTHOR_DATE=f"{repo.now - 86400} -0330")
    repo.git("config", "--unset", "i18n.commitEncoding")
    repo.git("tag", "-a", "-m", "Version one\n\nThe first.", "v1.0")
    repo.git("tag", "-a", "-m", "A tag of a tag", "v1.0-again", "v1.0")

    # Three branches joined at once, one of them with a first commit of its own.
    repo.git("checkout", "-q", "--orphan", "second-root")
    repo.git("rm", "-rqf", ".")
    repo.write("other/notes.txt", "from elsewhere\n")
    repo.now += 3600
    repo.git("add", "-A")
    repo.git("commit", "-q", "-m", "Another beginning")
    repo.git("checkout", "-q", "-b", "side", second)
    repo.write("docs/guide.txt", guide({10: "changed", 100: "changed as well"}))
    repo.commit("The same change to the guide, on the side")
    repo.git("checkout", "-q", "main")
    tree = repo.git("merge-tree", "--write-tree", "main", "side")
    repo.git("read-tree", "-u", "--reset", tree)
    repo.write("other/notes.txt", "from elsewhere\n")
    repo.git("add", "-A")
    tree = repo.git("write-tree")
    repo.now += 3600
    joined = repo.git("commit-tree", tree, "-p", "main", "-p", "side", "-p", "second-root", input=b"Join three\n")
    repo.git("reset", "-q", "--hard", joined)

    repo.commit("")  # nothing changed, and nothing said
    repo.git("update-index", "--add", "--cacheinfo", "160000,1234567890123456789012345678901234567890,vendor/lib")
    repo.now += 3600
    repo.git("commit", "-q", "-m", "Add a submodule")
    repo.write("docs/guide.txt", guide({10: "changed", 100: "changed as well", 150: "and the end"}))
    repo.write("docs/zeros.bin", bytes(40_000))
    repo.write("docs/noise.bin", random.Random(1).randbytes(3000))
    (repo.path / "vendor/lib").mkdir(parents=True, exist_ok=True)
    repo.now += 3600
    repo.git("add", "docs")
    repo.git("commit", "-q", "-m", "Finish the guide", GIT_AUTHOR_DATE=f"{repo.now} +0530", GIT_COMMITTER_DATE=f"{repo.now} +0530")
    # A clock that was wrong: newer than its child, so the order of dates is not the order of parents.
    repo.write("README.md", "# Everyday\n\nFrom the future.\n")
    repo.git("commit", "-q", "-am", "From the future", GIT_COMMITTER_DATE=f"{repo.now + 10 * 86400} +0000")
    repo.write("run.sh", "#!/bin/sh\necho run\n")
    repo.git("rm", "-q", "--cached", "link")
    repo.git("update-index", "--chmod=-x", "run.sh")
    repo.now += 3600
    repo.git("commit", "-q", "-m", "Back in the present")

    blob = repo.git("rev-parse", "HEAD:README.md")
    repo.git("tag", "-a", "-m", "Of a file", "a-file", blob)
    repo.git("tag", "a-tree", "HEAD^{tree}")
    repo.git("update-ref", "refs/remotes/origin/main", "HEAD~2")
    repo.git("update-ref", "refs/remotes/origin/feature/deep", "feature/deep")
    repo.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    repo.git("symbolic-ref", "refs/remotes/gone/HEAD", "refs/remotes/gone/main")
    repo.git("update-ref", "refs/notes/commits", "second-root")
    repo.git("update-ref", "refs/heads/zürich", "HEAD~1")
    return repo


def answers(repo):
    log = lambda *args: repo.git("log", "--format=%H", *args).replace("\n", " ")
    starts = ["main", "side second-root", "feature/deep zürich refs/remotes/origin/main", "v1.0-again"]
    paths = ["docs/guide.txt", "docs", "src/main.c", "src/util", "other", "link", "run.sh", "vendor/lib", "naïve café.txt", "README.md", "not/there", "src/main.c/none"]
    early, late = START + 5 * 3600, START + 12 * 3600
    queries = []
    for start in starts:
        queries.append((start, "", "", "", "", log(*start.split())))
        queries.append((start, "", early, "", "", log(f"--since={early}", *start.split())))
        queries.append((start, "", "", late, "", log(f"--until={late}", *start.split())))
        queries.append((start, "", early, late, "3", log(f"--since={early}", f"--until={late}", "-3", *start.split())))
        for path in paths:
            queries.append((start, path, "", "", "", log(*start.split(), "--", path)))
    queries.append(("main", "docs", early, late, "2", log(f"--since={early}", f"--until={late}", "-2", "main", "--", "docs")))
    return {
        "objects": repo.git("cat-file", "--batch-all-objects", "--batch-check"),
        "references": repo.git("for-each-ref", "--format=%(refname) %(objectname) %(symref)"),
        "tree": repo.git("ls-tree", "-r", "-t", "-z", "HEAD", raw=True).decode(),
        "commits": repo.git("log", "--all", "--encoding=UTF-8", "--format=%H%x00%T%x00%P%x00%an%x00%ae%x00%ad%x00%cn%x00%ce%x00%cd%x00%s%x00%B%x01", "--date=raw", raw=True).decode(),
        "tags": tags(repo),
        "histories": "\n".join("\x00".join(str(part) for part in query) for query in queries),
        "head": repo.git("rev-parse", "HEAD"),
    }


def tags(repo):
    fields = ["refname:short", "objecttype", "object", "type", "tag", "taggername", "taggeremail:trim", "taggerdate:raw", "contents"]
    return repo.git("for-each-ref", "refs/tags", "--format=" + "%00".join(f"%({field})" for field in fields) + "%01", raw=True).decode()


def copy(repo, name):
    shutil.copytree(repo.path, WORK / name, symlinks=True)
    made = Repo(WORK / name)
    made.now = repo.now
    return made


# What a repository is read from. The rest, such as hooks, logs and the index, is left out to keep the tests small.
LEFT_OUT = {"hooks", "logs", "index", "description", "COMMIT_EDITMSG", "info/exclude", "branches", "ORIG_HEAD", "AUTO_MERGE", "objects/info/packs", "objects/info/commit-graph"}


def archive(root, keep=lambda name: name.startswith(".git"), left_out=LEFT_OUT):
    """Every file and directory below [root] in one piece: a length and a name, then a length and the bytes."""
    out = bytearray()
    for path in sorted(root.rglob("*")):
        name = path.relative_to(root).as_posix()
        inside = re.sub(r"^(modules|worktrees)/[^/]+/", "", name.split(".git/", 1)[-1])
        if not keep(name) or any(inside == left or inside.startswith(left + "/") for left in left_out) or name.endswith(".rev"):
            continue
        out += struct.pack(">H", len(name.encode())) + name.encode()
        if path.is_dir():
            out += struct.pack(">i", -1)
            continue
        content = path.read_bytes()
        if "/objects/" not in "/" + name:
            for private in (str(WORK), str(WORK.resolve()), str(pathlib.Path.home())):
                if private.encode() in content:
                    sys.exit(f"{name} names a path of this machine")
        out += struct.pack(">i", len(content)) + content
    return bytes(out)


def constant(data):
    text = base64.b64encode(data).decode()
    # No constant may be longer than 65,535 bytes on the JVM.
    pieces = [text[i:i + 60_000] for i in range(0, len(text), 60_000)] or [""]
    rows = lambda piece: "\n".join("            " + piece[i:i + 120] for i in range(0, len(piece), 120))
    return ",\n".join(f'        """\n{rows(piece)}\n        """' for piece in pieces)


def emit(name, what, root, said=None, keep=None, left_out=LEFT_OUT):
    files = archive(root, keep or (lambda name: name.startswith(".git")), left_out)
    text = f"""// Written by fixtures/make-fixtures.py. Do not edit.

package com.oddlyclever.kgit.fixtures

/** {what} */
internal val {name}: Fixture = Fixture(
    files = listOf(
{constant(files)},
    ),
    answers = mapOf(
"""
    for key, value in (said or {}).items():
        text += f'        "{key}" to listOf(\n{constant(value.encode())},\n        ),\n'
    text += "    ),\n)\n"
    (OUT / f"{name[0].upper()}{name[1:]}.kt").write_text(text)
    print(f"{name}: {len(files)} bytes")


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    original = everyday()
    said = answers(original)
    # What committing a new file on main gives, for kgit to give the same.
    committing = copy(original, "committing")
    committing.git("checkout", "-q", "-f", "main")
    committing.write("notes/today.txt", "Written today.\n")
    committing.git("add", "notes/today.txt")
    committing.now = START + 100 * 3600
    # Only what is staged: the working tree has a file left untracked on purpose.
    committing.git("commit", "-q", "-m", "Notes for today\n\nWith a body.")
    said["committed"] = committing.git("rev-parse", "HEAD")
    said["committed-at"] = str(committing.now)
    # What merging gives: a branch and main each changing the guide, merged; then each changing the README, which
    # conflicts. kgit makes the same commits and merges, for the same ids, index and files.
    merging = copy(original, "merging")
    merging.git("checkout", "-q", "-f", "main")
    merging.git("checkout", "-q", "-b", "topic")
    def line(number, text):
        lines = (merging.path / "docs/guide.txt").read_text().split("\n")
        lines[number] = text
        merging.write("docs/guide.txt", "\n".join(lines))
    line(20, "changed by topic")
    merging.write("notes/topic.txt", "From the topic.\n")
    merging.now = START + 101 * 3600
    merging.git("add", "docs/guide.txt", "notes/topic.txt")
    merging.git("commit", "-q", "-m", "Topic")
    merging.git("checkout", "-q", "main")
    line(150, "changed on main")
    merging.now = START + 102 * 3600
    merging.git("add", "docs/guide.txt")
    merging.git("commit", "-q", "-m", "Main")
    merging.now = START + 103 * 3600
    merging.git("merge", "-q", "--no-edit", "topic")
    said["merged"] = merging.git("rev-parse", "HEAD")
    merging.git("checkout", "-q", "-b", "clash")
    merging.write("README.md", "# Clash\n")
    merging.now = START + 104 * 3600
    merging.git("commit", "-q", "-m", "Clash", "README.md")
    merging.git("checkout", "-q", "main")
    merging.write("README.md", "# Main\n")
    merging.now = START + 105 * 3600
    merging.git("commit", "-q", "-m", "Main again", "README.md")
    merging.now = START + 106 * 3600
    subprocess.run(["git", "merge", "-q", "clash"], cwd=merging.path, env={**merging.env, "GIT_AUTHOR_DATE": f"{merging.now} +0000", "GIT_COMMITTER_DATE": f"{merging.now} +0000"}, capture_output=True)
    said["conflicted-index"] = merging.git("-c", "core.quotePath=false", "ls-files", "-s")
    said["conflicted-readme"] = (merging.path / "README.md").read_text()
    said["conflicted-message"] = (merging.path / ".git/MERGE_MSG").read_text()
    emit("everyday", "A repository as a person's work leaves it, every object in a file of its own.", original.path, said)

    packed = copy(original, "packed")
    packed.git("repack", "-adfq", "--depth=50", "--window=50")
    packed.git("pack-refs", "--all")
    # Loose references beside packed ones: one that moved since, and one that is new.
    packed.git("update-ref", "refs/heads/side", "main")
    packed.git("update-ref", "refs/heads/newer", "light")
    emit("packed", "The same objects in one pack, with deltas that say how far back their base is, and a version 2 index.", packed.path,
         {"references": packed.git("for-each-ref", "--format=%(refname) %(objectname) %(symref)"), "deltas": chain(packed)})

    old = copy(original, "old")
    old.git("config", "pack.indexVersion", "1")
    old.git("config", "repack.useDeltaBaseOffset", "false")
    old.git("repack", "-adfq", "--depth=50", "--window=50")
    old.git("pack-refs", "--all")
    old.git("config", "core.bare", "true")
    bare = WORK / "bare"
    shutil.move(old.path / ".git", bare)
    emit("packedOld", "The same objects as git packed them once, bare: deltas that name their base by its id, and a version 1 index.", bare,
         {"deltas": chain(Repo(bare))}, keep=lambda name: True)

    far = copy(packed, "far")
    pack = next((far.path / ".git/objects/pack").glob("*.pack"))
    index = pack.with_suffix(".idx")
    index.unlink()
    pack.with_suffix(".rev").unlink(missing_ok=True)
    far.git("index-pack", "--index-version=2,0x40", "-o", str(index), str(pack))
    emit("packedFar", "The packed repository, its index written as if nearly every object were past 2 GiB.", far.path)

    small = new("small")
    small.write("a.txt", "a\n")
    first = small.commit("One")
    small.write("a.txt", "b\n")
    small.commit("Two")

    detached = copy(small, "detached")
    detached.git("checkout", "-q", "--detach", first)
    emit("detached", "HEAD at a commit and no branch.", detached.path, {"head": first})

    emit("unborn", "A repository just made: its branch has no commit.", new("unborn").path)

    borrowing = WORK / "borrowing"
    borrowing.mkdir()
    shutil.copytree(small.path, borrowing / "lender")
    borrower = new("borrowing/borrower")
    (borrower.path / ".git/objects/info").mkdir(exist_ok=True)
    (borrower.path / ".git/objects/info/alternates").write_text("# where the rest is\n../../../lender/.git/objects\n")
    borrower.git("reset", "-q", "--hard", first)
    borrower.write("own.txt", "own\n")
    own = borrower.commit("Its own", after=7200)
    emit("borrowing", "`borrower` takes the objects it does not have from `lender`, through a relative path.", borrowing,
         {"head": own, "history": borrower.git("log", "--format=%H")}, keep=lambda name: "/.git" in name or "/" not in name)

    together = WORK / "together"
    together.mkdir()
    shutil.copytree(small.path, together / "main")
    main_tree = Repo(together / "main")
    main_tree.git("config", "worktree.useRelativePaths", "true")
    main_tree.git("worktree", "add", "-q", "-b", "elsewhere", "../linked", first)
    linked = Repo(together / "linked")
    linked.write("in/side/file.txt", "here\n")
    linked.git("bisect", "start")
    linked.git("update-ref", "refs/worktree/mine", first)
    emit("together", "`main` and a second working tree of it, `linked`, whose `.git` is a file.", together,
         {"main": main_tree.git("rev-parse", "main"), "linked": first, "references": linked.git("for-each-ref", "--format=%(refname) %(objectname) %(symref)")},
         keep=lambda name: "/.git" in name or "/" not in name or name.startswith("linked/in"))

    holder = new("holder")
    holder.git("-c", "protocol.file.allow=always", "submodule", "add", "-q", str(small.path), "lib")
    for config in (holder.path / ".git/config", holder.path / ".git/modules/lib/config"):
        holder.git("config", "-f", str(config), "submodule.lib.url" if "modules" not in str(config) else "remote.origin.url", "https://example.com/lib.git")
    # And in .gitmodules, whose first version is an object already.
    holder.git("config", "-f", ".gitmodules", "submodule.lib.url", "https://example.com/lib.git")
    holder.git("add", ".gitmodules")
    holder.git("prune", "--expire=now")
    emit("holder", "A repository with a submodule, `lib`, whose `.git` is a file.", holder.path, {"lib": Repo(holder.path / "lib").git("rev-parse", "HEAD")},
         keep=lambda name: name.startswith(".git/") or name in (".git", "lib", "lib/.git"))

    shallow = WORK / "shallow"
    Repo(WORK).git("clone", "-q", "--depth=2", "-b", "main", "file://" + str(original.path), "shallow")
    shallow = Repo(shallow)
    shallow.git("config", "remote.origin.url", "https://example.com/everyday.git")
    emit("shallow", "The last two commits of everyday, cloned without what led to them.", shallow.path, {"history": shallow.git("log", "--format=%H")})

    new_names = new("sha256", "--object-format=sha256")
    new_names.write("a.txt", "a\n")
    new_names.commit("One")
    emit("sha256", "A repository whose objects are named by SHA-256.", new_names.path)
    table = new("reftable", "--ref-format=reftable")
    table.write("a.txt", "a\n")
    table.commit("One")
    emit("reftable", "A repository that keeps its references in a table.", table.path)

    working = working_tree()
    emit("working", "A working tree part way through some work: staged, changed, untracked, ignored and conflicted files, with its index.",
         working.path, {
             "status": status(working),
             "entries": working.git("ls-files", "-s"),
             "v3": base64.b64encode(index_as(working, 3)).decode(),
             "v4": base64.b64encode(index_as(working, 4)).decode(),
         }, keep=lambda name: True, left_out=LEFT_OUT - {"index", "info/exclude"})

    changed, first, second = changes()
    emit("changes", "Two commits with every kind of change between them: edits, renames, a binary file, modes, links, CRLF and no newline at the end.",
         changed.path, {
             "first": first, "second": second,
             "names": changed.git("diff", "--name-status", "-M", first, second),
             "patch": changed.git("-c", "core.quotepath=true", "diff", "-M", first, second, raw=True).decode(),
             "plain": changed.git("diff", "--no-renames", first, second, raw=True).decode(),
         })

    shutil.rmtree(WORK)


def changes():
    repo = new("changes")
    code = lambda change: "".join(f"int function{f}(int x) {{\n    if (x > {f}) {{\n        return x * {f};\n    }}\n{change(f)}    return 0;\n}}\n\n" for f in range(12))
    repo.write("src/code.c", code(lambda f: ""))
    rand = random.Random(5)
    long = "".join(f"line {i} {rand.randint(0, 999)}\n" for i in range(1, 301))
    repo.write("long.txt", long)
    repo.write("moved/same.txt", "the same contents, moved\nacross two lines\n")
    repo.write("moved/similar.txt", "".join(f"similar line {i}\n" for i in range(1, 21)))
    repo.write("gone.txt", "gone\n")
    repo.write("tail.txt", "no newline at the end")
    repo.write("data.bin", bytes([1, 2, 0, 3, 4]))
    repo.write("mode.sh", "echo\n")
    repo.write("crlf.txt", b"one\r\ntwo\r\nthree\r\n")
    (repo.path / "link").symlink_to("long.txt")
    first = repo.commit("One")
    repo.write("src/code.c", code(lambda f: f"    log({f});\n" if f % 4 == 1 else "").replace("return x * 7;", "return x * 70;"))
    lines = long.splitlines()
    for i in (5, 6, 50, 120, 121, 122, 200, 299):
        lines[i] = "changed " + lines[i]
    lines.insert(150, "inserted")
    del lines[80]
    repo.write("long.txt", "".join(line + "\n" for line in lines))
    (repo.path / "elsewhere").mkdir()
    (repo.path / "moved/same.txt").rename(repo.path / "elsewhere/same.txt")
    (repo.path / "moved/similar.txt").unlink()
    repo.write("elsewhere/similar.txt", "".join("a changed line\n" if i == 10 else f"similar line {i}\n" for i in range(1, 21)))
    (repo.path / "gone.txt").unlink()
    repo.write("tail.txt", "no newline at the end, still")
    repo.write("data.bin", bytes([1, 2, 0, 3, 5]))
    repo.write("mode.sh", "echo\n", executable=True)
    repo.write("crlf.txt", b"one\r\ntwo, changed\r\nthree\r\n")
    repo.write("added.txt", "new\n")
    repo.write("empty.txt", "")
    (repo.path / "link").unlink()
    repo.write("link", "a file where a link was\n")
    second = repo.commit("Two")
    return repo, first, second


def working_tree():
    repo = new("working")
    repo.git("config", "core.ignorecase", "false")
    repo.git("config", "core.precomposeunicode", "false")
    repo.git("config", "core.autocrlf", "false")
    repo.write("README.md", "# working\n")
    repo.write("src/main.c", "int main;\n")
    repo.write("src/util.c", "util\n")
    repo.write("docs/a.txt", "a\n")
    repo.write("gone.txt", "gone\n")
    repo.write("both.txt", "one\n")
    repo.write("clash.txt", "base\n")
    repo.write("crlf.txt", "one\ntwo\n")
    repo.write(".gitattributes", "*.txt text\n")
    repo.write(".gitignore", "*.log\nbuild/\n!keep.log\n/root-only\n")
    repo.write("src/.gitignore", "*.tmp\n/local\n")
    repo.commit("One")
    repo.git("checkout", "-q", "-b", "other")
    repo.write("clash.txt", "theirs\n")
    repo.commit("Theirs")
    repo.git("checkout", "-q", "main")
    repo.write("clash.txt", "ours\n")
    repo.commit("Ours")
    done = subprocess.run(["git", "merge", "-q", "other"], cwd=repo.path, env=repo.env, capture_output=True)
    if done.returncode == 0:
        sys.exit("the merge was meant to conflict")
    repo.write("README.md", "# working, changed\n")
    repo.git("add", "README.md")
    repo.write("src/main.c", "int main(void);\n")
    (repo.path / "gone.txt").unlink()
    repo.write("both.txt", "two\n")
    repo.git("add", "both.txt")
    repo.write("both.txt", "three\n")
    repo.write("new-staged.txt", "new\n")
    repo.git("add", "new-staged.txt")
    repo.git("rm", "-q", "--cached", "src/util.c")
    repo.write("crlf.txt", "one\r\ntwo\r\n")
    repo.write("docs/b.txt", "b\n")
    repo.write("fresh/deep/x.txt", "x\n")
    repo.write("app.log", "log\n")
    repo.write("keep.log", "kept\n")
    repo.write("build/out.o", "o\n")
    repo.write("src/x.tmp", "t\n")
    repo.write("src/local", "l\n")
    repo.write("src/deeper/local", "not anchored here\n")
    repo.write("root-only", "r\n")
    repo.write("src/root-only", "s\n")
    repo.write("secret.txt", "s\n")
    (repo.path / ".git/info").mkdir(exist_ok=True)
    (repo.path / ".git/info/exclude").write_text("secret.txt\n")
    (repo.path / "empty/inside").mkdir(parents=True)
    repo.write("later.txt", "later\n")
    repo.git("add", "-N", "later.txt")
    return repo


def status(repo):
    """git's status in the shape of kgit's Status.toString: staged and unstaged letters, then conflicts, untracked and ignored."""
    files, conflicted, untracked, ignored = [], [], [], []
    for line in repo.git("status", "--porcelain=v2", "--untracked-files=all", "--no-renames", "--ignored=matching").splitlines():
        if line[0] == "1":
            files.append((line.split(" ", 8)[8], line[2:4]))
        elif line[0] == "u":
            conflicted.append(line.split(" ", 10)[10])
        elif line[0] == "?":
            untracked.append(line[2:])
        elif line[0] == "!":
            ignored.append(line[2:])
    return "\n".join([f"{xy} {path}" for path, xy in sorted(files)] + [f"UU {p}" for p in sorted(conflicted)]
                     + [f"?? {p}" for p in sorted(untracked)] + [f"!! {p}" for p in sorted(ignored)])


def index_as(repo, version):
    copy = WORK / f"index-v{version}"
    shutil.copy(repo.path / ".git/index", copy)
    repo.git("update-index", "--index-version", str(version), GIT_INDEX_FILE=str(copy))
    return copy.read_bytes()


def chain(repo):
    """How many objects are stored as deltas, and how long the longest chain of them is."""
    packs = [str(path) for path in repo.path.rglob("*.idx")]
    lengths = [int(line.split()[5]) for line in repo.git("verify-pack", "-v", *packs).splitlines() if len(line.split()) == 7]
    if not lengths:
        sys.exit("git stored nothing as a delta")
    return f"{len(lengths)} {max(lengths)}"


main()
