#!/usr/bin/env python3
"""Merge per-ABI Kodi APKs into one Android App Bundle (unsigned).

usage: apks2aab.py AAPT2 BUNDLETOOL_JAR OUT.aab BASE.apk OTHER.apk...
"""
import json, os, re, subprocess, sys, tempfile, zipfile

aapt2, bundletool, out, base_apk, *others = sys.argv[1:]
SIGNATURE = re.compile(r'META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))$')


def module_path(name):
    if name == 'AndroidManifest.xml':
        return 'manifest/AndroidManifest.xml'
    if name == 'resources.pb' or name.startswith(('res/', 'assets/', 'lib/')):
        return name
    if re.match(r'classes\d*\.dex$', name):
        return 'dex/' + name
    return 'root/' + name


def shared_files(apk):
    """The files that must not differ between the ABIs: the code, resources and manifest."""
    with zipfile.ZipFile(apk) as z:
        return {i.filename: i.CRC for i in z.infolist()
                if not i.filename.startswith(('lib/', 'assets/', 'META-INF/'))}


for apk in others:
    base, other = shared_files(base_apk), shared_files(apk)
    differing = sorted(n for n in base.keys() | other.keys() if base.get(n) != other.get(n))
    if differing:
        sys.exit(f'ERROR: {apk} is not the same build as {base_apk}: {", ".join(differing[:10])}')

ADDON_XML = re.compile(r'assets/addons/[^/]+/addon\.xml$')
PLATFORM = re.compile(rb'<platform>([^<]*)</platform>')


def merged_addon_xmls():
    """A binary add-on's addon.xml names the platform of its APK, so the bundle's has to name all."""
    merged = {}
    for apk in others:
        with zipfile.ZipFile(base_apk) as base, zipfile.ZipFile(apk) as other:
            for name in filter(ADDON_XML.match, set(base.namelist()) & set(other.namelist())):
                ours, theirs = merged.get(name, base.read(name)), other.read(name)
                if ours == theirs:
                    continue
                if PLATFORM.sub(b'', ours) != PLATFORM.sub(b'', theirs):
                    sys.exit(f'ERROR: {name} differs between the APKs in more than its platform')
                platforms = PLATFORM.search(ours)[1].split()
                platforms += [p for p in PLATFORM.search(theirs)[1].split() if p not in platforms]
                merged[name] = PLATFORM.sub(b'<platform>' + b' '.join(platforms) + b'</platform>', ours)
                print('merged', name, b' '.join(platforms).decode())
    return merged


addon_xmls = merged_addon_xmls()

with tempfile.TemporaryDirectory() as tmp:
    proto = os.path.join(tmp, 'proto.apk')
    subprocess.run([aapt2, 'convert', '--output-format', 'proto', '-o', proto, base_apk], check=True)
    module = os.path.join(tmp, 'base.zip')
    stored, seen = [], {}
    with zipfile.ZipFile(module, 'w', zipfile.ZIP_DEFLATED) as dst:
        def add(name, data):
            seen[name] = data
            dst.writestr(module_path(name), data)

        with zipfile.ZipFile(proto) as src:
            for name in src.namelist():
                if not SIGNATURE.match(name) and not name.endswith('/'):
                    add(name, addon_xmls.get(name) or src.read(name))
        with zipfile.ZipFile(base_apk) as src:
            stored = [module_path(i.filename) for i in src.infolist()
                      if i.compress_type == zipfile.ZIP_STORED and i.filename.startswith(('assets/', 'res/'))]
        # From the other ABIs: their libraries, and the files only they have
        for apk in others:
            with zipfile.ZipFile(apk) as src:
                for name in src.namelist():
                    if name.startswith(('lib/', 'assets/')) and name not in seen and not name.endswith('/'):
                        if name.startswith('assets/'):
                            print('adding', name)
                        add(name, src.read(name))

    config = os.path.join(tmp, 'BundleConfig.json')
    with open(config, 'w') as f:
        json.dump({'compression': {'uncompressedGlob': stored},
                   'optimizations': {'uncompressNativeLibraries': {'enabled': False}}}, f)
    if os.path.exists(out):
        os.remove(out)
    subprocess.run(['java', '-jar', bundletool, 'build-bundle', f'--modules={module}',
                    f'--output={out}', f'--config={config}'], check=True)
    print('uncompressed entries kept:', len(stored))
