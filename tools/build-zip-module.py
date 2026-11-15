#!/usr/bin/env python3
"""Compile a module's own classes with D8 and produce a deterministic format-v1 ZIP."""
import argparse
from pathlib import Path
import os
import subprocess
import tempfile
import zipfile


def build(args):
    sdk = Path(args.sdk)
    d8 = sdk / "build-tools" / args.build_tools / "d8"
    metadata = Path(args.module_dir)
    if not d8.is_file():
        raise ValueError(f"D8 not found: {d8}")
    if not (metadata / "module.prop").is_file():
        raise ValueError("module.prop is required")
    with tempfile.TemporaryDirectory(prefix="commposed-zip-") as work:
        work = Path(work)
        classes = work / "classes.jar"
        if args.aar:
            with zipfile.ZipFile(args.aar) as aar:
                classes.write_bytes(aar.read("classes.jar"))
        else:
            classes.write_bytes(Path(args.classes_jar).read_bytes())
        programs = [classes] + [Path(path) for path in args.program_jar]
        # API dependencies must be compileOnly; packaging them would hide the framework binding.
        for program in programs:
          with zipfile.ZipFile(program) as jar:
            if any(name.startswith(("io/github/libxposed/api/", "org/commposed/api/"))
                   and name.endswith(".class") for name in jar.namelist()):
                raise ValueError("Framework API classes must not be included in the module")
        dex = work / "dex"
        dex.mkdir()
        command = [str(d8), "--release", "--min-api", "27", "--output", str(dex)]
        for path in args.classpath:
            command += ["--classpath", path]
        subprocess.run(command + [str(program) for program in programs], check=True)
        files = {}
        for root in (metadata, dex):
            for path in sorted(root.rglob("*")):
                if path.is_symlink():
                    raise ValueError(f"Symlink is not a module file: {path}")
                if not path.is_file():
                    continue
                name = path.relative_to(root).as_posix()
                if name in files or name.endswith((".apk", ".aar", ".jar")):
                    raise ValueError(f"Duplicate or unexpected module file: {name}")
                files[name] = path
        target = Path(args.output)
        target.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".module-", delete=False) as temp:
            temporary = Path(temp.name)
        try:
            with zipfile.ZipFile(temporary, "w", zipfile.ZIP_DEFLATED) as output:
                for name, path in sorted(files.items()):
                    info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    info.external_attr = 0o100644 << 16
                    output.writestr(info, path.read_bytes())
            os.replace(temporary, target)
        finally:
            temporary.unlink(missing_ok=True)
        print(target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--aar")
    source.add_argument("--classes-jar")
    parser.add_argument("--module-dir", required=True)
    parser.add_argument("--sdk", default=os.environ.get("ANDROID_HOME"), required=not os.environ.get("ANDROID_HOME"))
    parser.add_argument("--build-tools", default="37.0.0")
    parser.add_argument("--program-jar", action="append", default=[], help="Additional runtime dependency JAR; never supply API JARs")
    parser.add_argument("--classpath", action="append", default=[])
    parser.add_argument("--output", required=True)
    build(parser.parse_args())


if __name__ == "__main__":
    main()
