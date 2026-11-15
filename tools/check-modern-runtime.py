#!/usr/bin/env python3
"""Check the final framework ZIP's DEX class definitions, including nested APKs."""
import argparse
import io
from pathlib import Path
import struct
import zipfile

BANNED = (
    "Lde/robv/android/xposed/", "Lorg/commposed/legacy/", "Lxposed/dummy/",
    "Landroid/content/res/XResources", "Landroid/content/res/XModuleResources",
    "Lorg/commposed/nativebridge/ResourcesHook;",
)
REQUIRED = {
    "Lorg/commposed/api/CommPosedResources;", "Lorg/commposed/api/CommPosedStorage;",
    "Lio/github/libxposed/api/XposedModule;",
}


def definitions(data):
    if len(data) < 112 or data[:4] != b"dex\n":
        raise ValueError("Invalid DEX")

    def integer(offset):
        return struct.unpack_from("<I", data, offset)[0]

    strings, types = integer(60), integer(68)
    count, classes = integer(96), integer(100)
    result = set()
    for index in range(count):
        type_index = integer(classes + index * 32)
        string_index = integer(types + type_index * 4)
        offset = integer(strings + string_index * 4)
        for _ in range(5):
            byte = data[offset]
            offset += 1
            if not byte & 128:
                break
        else:
            raise ValueError("Invalid DEX string")
        end = data.index(0, offset)
        result.add(data[offset:end].decode("utf-8", errors="replace"))
    return result


def inspect(archive, prefix=""):
    runtime = set()
    for name in archive.namelist():
        if name.endswith(".dex"):
            classes = definitions(archive.read(name))
            invalid = sorted(c for c in classes if c.startswith(BANNED))
            if invalid:
                raise ValueError(f"{prefix}{name}: legacy runtime definitions: {invalid}")
            if name.startswith("framework/"):
                runtime.update(classes)
        elif name.endswith(".apk"):
            with zipfile.ZipFile(io.BytesIO(archive.read(name))) as apk:
                inspect(apk, prefix + name + "!/")
                if name in ("daemon.apk", "manager.apk"):
                    classes = set().union(*(
                        definitions(apk.read(dex)) for dex in apk.namelist()
                        if dex.endswith(".dex")
                    ))
                    if "Lorg/commposed/ipc/ZipModuleInfo;" not in classes:
                        raise ValueError(f"{prefix}{name}: ZIP list parcelable was renamed or removed")
    return runtime


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("framework_zip", type=Path)
    args = parser.parse_args()
    with zipfile.ZipFile(args.framework_zip) as archive:
        runtime = inspect(archive)
    missing = REQUIRED - runtime
    if missing:
        raise ValueError(f"Missing modern API definitions: {sorted(missing)}")
    print(f"{args.framework_zip.name}: modern runtime verified ({len(runtime)} framework classes)")


if __name__ == "__main__":
    main()
