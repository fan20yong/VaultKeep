"""Build a new Windows x64 release from a Compose createDistributable image."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from zipfile import ZipFile, ZIP_DEFLATED

PROJECT = Path(__file__).resolve().parents[1]
BUILD = (PROJECT / "composeApp/build" if str(PROJECT).isascii() else
         Path.home() / "AppData/Local/Temp/vaultkeep-gradle-build/composeApp")
IMAGE = BUILD / "compose/binaries/main/app/VaultKeep"
ICON_PATH = "androidx/compose/material/icons/"
# JVM class names, descriptors and generic signatures. Dotted Kotlin ReplaceWith
# annotations also name properties (e.g. ArrowBack), not just JVM classes.
ICON_REF = re.compile(rb"androidx/compose/material/icons/[a-zA-Z0-9_$/]+")
SQLITE_NATIVE = "org/sqlite/native/"
SQLITE_DLL = SQLITE_NATIVE + "Windows/x86_64/sqlitejdbc.dll"
MAIN = "com.vaultkeep.app.MainKt"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def check_x64(data, name):
    offset = struct.unpack_from("<I", data, 60)[0]
    require(data[:2] == b"MZ" and data[offset:offset+6] == b"PE\0\0\x64\x86",
            f"Expected Windows x64 PE: {name}")


def check_image(root, version):
    for pe in ("VaultKeep.exe", "runtime/bin/server/jvm.dll", "app/skiko-windows-x64.dll"):
        with (root / pe).open("rb") as stream:
            check_x64(stream.read(4096), pe)
    app = root / "app"
    xml = ET.parse(app / ".jpackage.xml").getroot()
    require(xml.get("platform") == "windows" and xml.findtext("app-version") == version
            and xml.findtext("main-class") == MAIN and xml.findtext("main-launcher") == "VaultKeep",
            f"Unexpected jpackage metadata for {version}")
    lines = (app / "VaultKeep.cfg").read_text(encoding="utf-8-sig").splitlines()
    option = "java-options=-Djpackage.app-version="
    require([s for s in lines if s.startswith(option)] == [option + version],
            f"CFG version mismatch, expected {version}")
    require([s for s in lines if s.startswith("app.mainclass=")] == ["app.mainclass=" + MAIN],
            "Unexpected main class")
    classpath = [s for s in lines if s.startswith("app.classpath=")]
    jars = sorted(app.glob("*.jar"))
    require(sorted(classpath) == sorted("app.classpath=$APPDIR\\" + p.name for p in jars),
            "CFG classpath does not match app JARs")
    with ZipFile(next(app.glob("composeApp-desktop-*.jar"))) as jar:
        jar.getinfo(MAIN.replace(".", "/") + ".class")
    return jars


def icon_refs(data):
    return {s.decode("ascii") for s in ICON_REF.findall(data)}


def scan_icons(jars):
    classes, refs = set(), set()
    for path in jars:
        with ZipFile(path) as jar:
            for name in jar.namelist():
                if name.endswith(".class"):
                    if name.startswith(ICON_PATH):
                        classes.add(name[:-6])
                    refs.update(icon_refs(jar.read(name)))
    return classes, refs


def rewrite_jar(path, keep):
    # Change the hashed name as well as the matching CFG entry.
    temp = path.with_suffix(".partial")
    with ZipFile(path) as source, ZipFile(temp, "x", ZIP_DEFLATED) as target:
        for item in source.infolist():
            name = item.filename
            require(not re.match(r"(?i)^META-INF/(?:SIG-|[^/]+\.(?:SF|RSA|DSA|EC)$)", name),
                    f"Will not repack signed JAR: {path.name}")
            if keep(name):
                target.writestr(item, source.read(item))
    base = re.sub(r"-[a-fA-F0-9]{32}$", "", path.stem)
    new = path.with_name(f"{base}-vk-win64-{sha256(temp)[:16]}.jar")
    temp.rename(new)
    path.chmod(0o600)
    path.unlink()
    return new


def slim(root, jars):
    app = root / "app"
    icons, = app.glob("material-icons-extended-desktop-*.jar")
    sqlite, = app.glob("sqlite-jdbc-*.jar")
    available, refs = scan_icons(p for p in jars if p != icons)
    with ZipFile(icons) as jar:
        candidates = {s[:-6] for s in jar.namelist() if s.endswith(".class")}
        # Follow transitive dependencies, including any nested classes.
        pending = refs & candidates
        kept = set()
        while pending:
            entry = pending.pop()
            kept.add(entry)
            pending.update((icon_refs(jar.read(entry + ".class")) & candidates) - kept)
    require(kept and not refs - available - kept, "Missing required icon classes")
    new_icons = rewrite_jar(icons, lambda n: not n.endswith(".class") or n[:-6] in kept)
    new_sqlite = rewrite_jar(sqlite, lambda n: not n.startswith(SQLITE_NATIVE) or n == SQLITE_DLL)
    with ZipFile(new_sqlite) as jar:
        check_x64(jar.read(SQLITE_DLL), SQLITE_DLL)
        jar.getinfo("org/sqlite/JDBC.class")
        require(b"org.sqlite.JDBC" in jar.read("META-INF/services/java.sql.Driver"),
                "Missing SQLite JDBC driver provider")
    cfg = app / "VaultKeep.cfg"
    data = cfg.read_bytes()
    for old, new in ((icons, new_icons), (sqlite, new_sqlite)):
        data = data.replace(old.name.encode(), new.name.encode())
    cfg.chmod(0o600)
    cfg.write_bytes(data)
    return f"{len(kept)}/{len(candidates)}"


def verify_launcher(root, version, thumbprint, timestamp):
    command = [shutil.which("pwsh") or "powershell.exe", "-NoProfile", "-NonInteractive",
               "-File", str(Path(__file__).with_name("windows_launcher.ps1")),
               "-Launcher", str(root / "VaultKeep.exe"), "-Version", version]
    if thumbprint is not None:
        require(re.fullmatch("[0-9A-Fa-f]{40}", thumbprint), "Expected 40 hexadecimal thumbprint digits")
        command.extend(["-Thumbprint", thumbprint])
    if timestamp:
        require(thumbprint, "--timestamp-url requires --sign-thumbprint")
        command.extend(["-TimestampUrl", timestamp])
    return subprocess.check_output(command, text=True).strip()


def files(root):
    return sorted(p for p in root.rglob("*") if p.is_file())


def archive(root, name, output):
    checksums = {p.relative_to(root).as_posix(): sha256(p) for p in files(root)}
    manifest = root / "SHA256SUMS.txt"
    with manifest.open("x", encoding="utf-8", newline="\n") as stream:
        for path, digest in checksums.items():
            stream.write(f"{digest}  {path}\n")
    checksums[manifest.name] = sha256(manifest)
    with ZipFile(output, "x", ZIP_DEFLATED) as package:
        for path in checksums:
            package.write(root / path, f"{name}/{path}")
        # jpackage references this directory even when no resources are bundled.
        package.write(root / "app/resources", f"{name}/app/resources/")
    with ZipFile(output) as package:
        for path, digest in checksums.items():
            require(hashlib.sha256(package.read(f"{name}/{path}")).hexdigest() == digest,
                    f"Archive verification failed for {path}")


def release(source, output, version, build, thumbprint=None, timestamp=None):
    require(os.name == "nt", "Run on Windows")
    require(not output.resolve().is_relative_to(source.resolve()), "Output inside source image")
    name = f"VaultKeep-Windows-v{version}"
    targets = [output / (name + suffix) for suffix in ("", ".zip", ".zip.sha256")]
    for path in targets:
        require(not path.exists(), f"Output already exists: {path}")
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output, prefix=".vk-") as folder:
        stage = Path(folder)
        root = stage / "image"
        # Only include the jpackage image, never sibling files from the project.
        root.mkdir()
        for part in ("runtime", "app"):
            shutil.copytree(source / part, root / part)
        shutil.copy2(source / "VaultKeep.exe", root / "VaultKeep.exe")
        before = sum(p.stat().st_size for p in files(root))
        jars = check_image(root, version)
        signature = verify_launcher(root, version, thumbprint, timestamp)
        count = slim(root, jars)
        classes, refs = scan_icons(check_image(root, version))
        require(not refs - classes, f"Unresolved icon references: {sorted(refs - classes)}")
        status = "未签名" if signature == "NotSigned" else "已签名"
        source_notice = PROJECT / "composeApp/src/jvmAndAndroidMain/kotlin/com/vaultkeep/app/state/PinyinSyllables.kt"
        notice = source_notice.read_text(encoding="utf-8").split("/*", 1)[1].split("*/", 1)[0]
        (root / "UNICODE-NOTICE.txt").write_text(notice.strip() + "\n", encoding="utf-8")
        notes = PROJECT / "docs" / f"windows-{version}.md"
        if notes.is_file():
            shutil.copyfile(notes, root / "RELEASE_NOTES.md")
        (root / "BUILD_INFO.txt").write_text(
            f"VaultKeep Windows x64 v{version} (build {build})\n"
            f"VaultKeep.exe {status} / Authenticode {signature}\n"
            f"Material Icons Extended 保留 {count} 个类，SQLite JDBC 保留 Windows x64 本机库。\n"
            "请先通过可信渠道独立核对 ZIP 的 SHA-256。SHA256SUMS.txt 列出包内其余文件的摘要。\n"
            "更新前请先备份密码库，退出旧版。将整个 ZIP 解压到新目录，运行 VaultKeep.exe。\n"
            "请保留旧版目录，确认新版能正常解锁密码库后再决定是否清理旧版。\n",
            encoding="utf-8-sig")
        (root / "app/resources").mkdir(exist_ok=True)
        package = stage / targets[1].name
        archive(root, name, package)
        digest = sha256(package)
        sidecar = stage / targets[2].name
        sidecar.write_text(f"{digest}  {package.name}\n", encoding="ascii")
        after = sum(p.stat().st_size for p in files(root))
        size = package.stat().st_size
        for src, dst in zip((root, package, sidecar), targets):
            src.rename(dst)  # Windows rename refuses to overwrite existing files.
        print(f"{name}, build {build}, EXE {signature}, icons {count}")
        print(f"Image {before} -> {after} bytes, ZIP {size} bytes")
        print(f"{digest}  {targets[1]}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=IMAGE)
    parser.add_argument("--output", type=Path, default=PROJECT.parent / "releases")
    parser.add_argument("--sign-thumbprint")
    parser.add_argument("--timestamp-url")
    args = parser.parse_args()
    properties = (PROJECT / "gradle.properties").read_text(encoding="utf-8-sig")
    version, = re.findall(r"(?m)^vaultkeepVersion=(\d+\.\d+\.\d+)$", properties)
    build, = re.findall(r"(?m)^vaultkeepBuild=(\d+)$", properties)
    release(args.source, args.output, version, build, args.sign_thumbprint, args.timestamp_url)
