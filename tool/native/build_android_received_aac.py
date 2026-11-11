#!/usr/bin/env python3
"""Pinned Android AAC SDK; no product installer, Gradle, cache adoption or IO.

Run actual builds inside the shared Android machine gate. A missing/corrupt SDK
must never trigger an implicit build or a system-codec fallback in the app.
Archive acquisition/extraction and verified copies reuse the Linux SDK builder.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tarfile

if __package__ in (None, ''):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from tool.native import build_linux_recording as common

ROOT = Path(__file__).resolve().parents[2]
RECIPE = Path(__file__).with_name('android_received_aac_recipe.json')
SOURCES = (
    'android/native/nonet_received_aac.c',
    'android/native/nonet_received_aac.h',
    'android/native/nonet_received_aac_jni.c',
    'android/compat/flutter_webrtc/ReceivedAacEncoder.java',
)
RECIPES = (Path(__file__), RECIPE, Path(common.__file__), common.RECIPE_PATH)
ABIS = ('armeabi-v7a', 'arm64-v8a', 'x86_64')


def load_recipe(path: Path = RECIPE) -> dict:
    recipe = json.loads(path.read_text())
    if (set(recipe) != {'version', 'ndkRevision', 'minimumApi', 'ffmpeg',
                        'configure', 'abis', 'libraries'} or recipe['version'] != 1 or
            recipe['ndkRevision'] != '28.2.13676358' or recipe['minimumApi'] != 24 or
            set(recipe['abis']) != set(ABIS)):
        raise ValueError('Review the Android AAC recipe version/toolchain')
    # Reuse the exact source pin already reviewed for Linux. Android's encoder
    # configuration remains separate from the Linux muxer/decoder/VP8 profile.
    pin = common.load_recipe()['ffmpeg']
    if recipe['ffmpeg'] != {key: pin[key] for key in
                          ('version', 'url', 'archive', 'sha256', 'bytes', 'root', 'notices')}:
        raise ValueError('Review the shared FFmpeg source pin')
    flags = recipe['configure']
    required = {'--disable-everything', '--disable-autodetect', '--disable-network',
                '--disable-programs', '--disable-gpl', '--disable-nonfree',
                '--enable-shared', '--disable-static', '--enable-encoder=aac',
                '--disable-avformat', '--disable-avdevice', '--disable-avfilter',
                '--disable-swscale', '--enable-swresample', '--disable-asm',
                '--build-suffix=_nonet_aac', '--disable-doc', '--disable-debug'}
    if len(flags) != len(required) or set(flags) != required:
        raise ValueError('Review the minimal Android shared AAC configuration')
    expected = [f'lib{name}_nonet_aac.so' for name in ('avcodec', 'avutil', 'swresample')]
    expected += ['libnonet_received_aac.so', 'libnonet_received_aac_jni.so']
    if recipe['libraries'] != expected:
        raise ValueError('Review the private Android AAC library set')
    return recipe


def inputs() -> dict:
    return {name: common.digest(ROOT / name) for name in SOURCES}


def regular_inventory(root: Path) -> dict:
    if root.resolve(strict=True) != root.absolute() or not stat.S_ISDIR(root.lstat().st_mode):
        raise ValueError('SDK directory aliases are not admitted')
    for directory, children, files in os.walk(root, followlinks=False):
        for name in children + files:
            info = (Path(directory) / name).lstat()
            if name in children:
                if not stat.S_ISDIR(info.st_mode):
                    raise ValueError('SDK directory links are not admitted')
            elif not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise ValueError('SDK files must be ordinary independent files')
    return common.inventory(root)


def toolchain(ndk: Path, recipe: dict) -> Path:
    ndk = ndk.absolute()
    if ndk.resolve(strict=True) != ndk:
        raise ValueError('NDK directory aliases are not admitted')
    properties = (ndk / 'source.properties').read_text()
    revision = re.findall(r'^Pkg.Revision\s*=\s*(\S+)\s*$', properties, re.MULTILINE)
    if revision != [recipe['ndkRevision']]:
        raise ValueError('Original Android NDK revision changed')
    tools = ndk / 'toolchains/llvm/prebuilt/linux-x86_64/bin'
    for name in ('llvm-ar', 'llvm-nm', 'llvm-ranlib', 'llvm-strip', 'llvm-readelf',
                 *(entry['compiler'] for entry in recipe['abis'].values())):
        if Path(name).name != name or not (tools / name).is_file():
            raise ValueError('Original Android compiler/tool missing')
    return tools


def library_info(path: Path, abi: dict, readelf: Path, libraries: list[str]) -> dict:
    if not stat.S_ISREG(path.lstat().st_mode) or path.stat().st_nlink != 1:
        raise ValueError('Shared Android codec must be an ordinary file')
    with path.open('rb') as source:
        header = source.read(64)
    if (len(header) != 64 or header[:4] != b'\x7fELF' or header[4] != abi['elfClass'] or
            header[5:7] != b'\x01\x01' or int.from_bytes(header[16:18], 'little') != 3 or
            int.from_bytes(header[18:20], 'little') != abi['machine']):
        raise ValueError('Android codec ELF class/machine changed')
    read = subprocess.run([str(readelf), '--dynamic', '--program-headers', '--wide', str(path)],
                          check=True, capture_output=True, text=True)
    soname = re.findall(r'\(SONAME\).*\[([^\]]+)\]', read.stdout)
    needed = re.findall(r'\(NEEDED\).*\[([^\]]+)\]', read.stdout)
    alignment = [int(line.split()[-1], 0) for line in read.stdout.splitlines()
                 if line.strip().startswith('LOAD ')]
    if (soname != [path.name] or not alignment or min(alignment) < 16384 or
            re.search(r'\((?:RUNPATH|RPATH)\)', read.stdout) or
            not set(needed) <= set(libraries) | {'libc.so', 'libm.so', 'libdl.so'}):
        raise ValueError('Android codec SONAME, dependency or 16K alignment changed')
    return dict(soname=soname[0], needed=needed, loadAlignment=alignment,
                elfClass=abi['elfClass'], machine=abi['machine'])


def verify(bundle: Path, ndk: Path) -> dict:
    recipe = load_recipe()
    tools = toolchain(ndk, recipe)
    actual = regular_inventory(bundle)
    manifest = json.loads((bundle / 'manifest.json').read_text())
    if (set(manifest) != {'version', 'recipeSha256', 'builderSha256', 'nativeInputs',
                         'sourcePin', 'ndkRevision', 'ndkPropertiesSha256', 'abis', 'files'} or
            manifest['version'] != 1 or manifest['recipeSha256'] != common.digest(RECIPE) or
            manifest['builderSha256'] != common.digest(Path(__file__)) or
            manifest['nativeInputs'] != inputs() or manifest['sourcePin'] != recipe['ffmpeg'] or
            manifest['ndkRevision'] != recipe['ndkRevision'] or
            manifest['ndkPropertiesSha256'] != common.digest(ndk / 'source.properties') or
            set(manifest['abis']) != set(ABIS)):
        raise ValueError('Android AAC SDK provenance changed')
    actual.pop('manifest.json')
    if actual != manifest['files']:
        raise ValueError('Android AAC SDK file inventory changed')
    directories = {str(path.relative_to(bundle)) for path in bundle.rglob('*') if path.is_dir()}
    expected_directories = {str(parent) for name in actual for parent in Path(name).parents
                            if parent != Path('.')}
    if directories != expected_directories:
        raise ValueError('Foreign or empty Android AAC SDK directory')
    for name, digest in inputs().items():
        if common.digest(bundle / 'sources' / Path(name).name) != digest:
            raise ValueError('Embedded original AAC source changed')
    for path in RECIPES:
        if common.digest(bundle / 'recipes' / path.name) != common.digest(path):
            raise ValueError('Embedded original AAC recipe changed')
    archive = bundle / 'sources' / recipe['ffmpeg']['archive']
    if (archive.stat().st_size != recipe['ffmpeg']['bytes'] or
            common.digest(archive) != recipe['ffmpeg']['sha256']):
        raise ValueError('Embedded original FFmpeg source changed')
    with tarfile.open(archive) as source:
        for name in recipe['ffmpeg']['notices']:
            original = source.extractfile(recipe['ffmpeg']['root'] + '/' + name)
            if original is None or original.read() != (bundle / 'licenses' / name).read_bytes():
                raise ValueError('Embedded original FFmpeg notice changed')
    for abi in ABIS:
        configuration = bundle / 'configuration' / abi
        config = (configuration / 'config.h').read_text()
        for key in ('NETWORK', 'GPL', 'GPLV3', 'NONFREE', 'AVFORMAT', 'AVDEVICE', 'AVFILTER', 'SWSCALE'):
            if not re.search(r'^#define CONFIG_' + key + r' 0$', config, re.MULTILINE):
                raise ValueError('Android AAC configuration enables an unexpected subsystem')
        components = (configuration / 'config_components.h').read_text()
        enabled = re.findall(r'^#define (CONFIG_\w+_(?:ENCODER|DECODER|MUXER|DEMUXER|PROTOCOL|PARSER|FILTER|HWACCEL|INDEV|OUTDEV)) 1$',
                             components, re.MULTILINE)
        if enabled != ['CONFIG_AAC_ENCODER']:
            raise ValueError('Android AAC configuration contains unexpected media components')
        directory = bundle / 'jniLibs' / abi
        if set(path.name for path in directory.iterdir()) != set(recipe['libraries']):
            raise ValueError('Missing or foreign Android AAC runtime library')
        if set(manifest['abis'][abi]) != set(recipe['libraries']):
            raise ValueError('Unknown Android AAC library metadata')
        for name in recipe['libraries']:
            info = library_info(directory / name, recipe['abis'][abi],
                                tools / 'llvm-readelf', recipe['libraries'])
            if info != manifest['abis'][abi][name]:
                raise ValueError('Android AAC SDK library metadata changed')
    return manifest


class Builder:
    def __init__(self, output: Path, ndk: Path):
        if (sys.platform != 'linux' or
                not re.fullmatch(r'[A-Za-z0-9_./+-]+', str(output.absolute())) or
                not re.fullmatch(r'[A-Za-z0-9_./+-]+', str(ndk.absolute()))):
            raise ValueError('Use Linux and a build path without shell metacharacters')
        self.recipe = load_recipe()
        self.ndk = ndk.absolute()
        self.tools = toolchain(self.ndk, self.recipe)
        self.original_inputs = inputs()
        self.original_recipes = {str(path): common.digest(path) for path in RECIPES}
        self.root = output.absolute()
        if self.root.parent.resolve(strict=True) != self.root.parent:
            raise ValueError('Build output parent aliases are not admitted')
        self.root.mkdir(mode=0o700)  # No reuse, cleanup or adoption on failure.
        for name in ('logs', 'archives', 'work', 'install', 'bundle', 'tmp'):
            (self.root / name).mkdir(mode=0o700)

    def unchanged(self):
        if (inputs() != self.original_inputs or
                any(common.digest(Path(name)) != digest for name, digest in self.original_recipes.items())):
            raise ValueError('Original AAC build sources changed')

    def run(self, name: str, command: list, directory: Path, environment: dict):
        self.unchanged()
        command = list(map(str, command))
        print(json.dumps(dict(step=name)), flush=True)
        with (self.root / 'logs' / (name + '.log')).open('x') as log:
            child = subprocess.Popen(command, cwd=directory, env=environment,
                                     stdout=log, stderr=subprocess.STDOUT)
            code = child.wait()
        common.write_json(self.root / 'logs' / (name + '.json'),
                          dict(step=name, command=command, pid=child.pid, exit=code))
        if code:
            raise RuntimeError('Android AAC build failed; retained log: ' + name)
        self.unchanged()

    def build(self, archive: Path | None = None) -> Path:
        pin = self.recipe['ffmpeg']
        saved = self.root / 'archives' / pin['archive']
        common.copy_source(pin, saved, archive)
        source = self.root / 'source'
        common.extract_source(saved, source, pin['root'])
        bundle = self.root / 'bundle'
        for name in ('jniLibs', 'include', 'configuration', 'sources', 'recipes', 'licenses'):
            (bundle / name).mkdir()
        common.copy_verified(saved, bundle / 'sources' / pin['archive'])
        for name in SOURCES:
            common.copy_verified(ROOT / name, bundle / 'sources' / Path(name).name)
        for path in RECIPES:
            common.copy_verified(path, bundle / 'recipes' / path.name)
        for name in pin['notices']:
            if Path(name).name != name:
                raise ValueError('Invalid original notice filename')
            common.copy_verified(source / name, bundle / 'licenses' / name)
        environment = {key: value for key, value in os.environ.items()
                       if key in ('HOME', 'USER', 'LOGNAME', 'LANG')}
        environment.update(PATH=str(self.tools) + os.pathsep + os.defpath, LC_ALL='C',
                           TMPDIR=str(self.root / 'tmp'), GIT_CONFIG_NOSYSTEM='1',
                           GIT_CEILING_DIRECTORIES=str(self.root))
        metadata = {}
        for abi in ABIS:
            spec = self.recipe['abis'][abi]
            work = self.root / 'work' / abi
            work.mkdir()
            install = self.root / 'install' / abi
            compiler = self.tools / spec['compiler']
            command = [source / 'configure', *self.recipe['configure'], '--target-os=android',
                '--enable-cross-compile', '--arch=' + spec['arch'], '--cc=' + str(compiler),
                '--ar=' + str(self.tools / 'llvm-ar'), '--nm=' + str(self.tools / 'llvm-nm'),
                '--ranlib=' + str(self.tools / 'llvm-ranlib'), '--strip=' + str(self.tools / 'llvm-strip'),
                '--prefix=' + str(install), '--extra-cflags=-fPIC',
                '--extra-ldflags=-Wl,-z,max-page-size=16384']
            if spec['cpu']:
                command.append('--cpu=' + spec['cpu'])
            self.run(abi + '-configure', command, work, environment)
            self.run(abi + '-make', ['make', '-j2'], work, environment)
            self.run(abi + '-install', ['make', 'install'], work, environment)
            include = bundle / 'include' / abi
            include.mkdir()
            installed_headers = install / 'include'
            if set(path.name for path in installed_headers.iterdir()) != {
                    'libavcodec', 'libavutil', 'libswresample'}:
                raise ValueError('Installed Android header roots changed')
            for name in regular_inventory(installed_headers):
                if Path(name).suffix != '.h':
                    raise ValueError('Foreign installed Android SDK header')
                target = include / name
                target.parent.mkdir(parents=True, exist_ok=True)
                common.copy_verified(installed_headers / name, target)
            configuration = bundle / 'configuration' / abi
            configuration.mkdir()
            for name in ('config.h', 'config_components.h', 'ffbuild/config.mak'):
                target = configuration / name
                target.parent.mkdir(parents=True, exist_ok=True)
                common.copy_verified(work / name, target)
            common.write_json(configuration / 'commands.json', dict(configure=list(map(str, command))))
            libraries = bundle / 'jniLibs' / abi
            libraries.mkdir()
            for name in self.recipe['libraries'][:3]:
                common.copy_verified(install / 'lib' / name, libraries / name)
            for name, sources, links in [
                ('libnonet_received_aac.so', ['nonet_received_aac.c'],
                 ['-lavcodec_nonet_aac', '-lavutil_nonet_aac', '-lswresample_nonet_aac', '-lm']),
                ('libnonet_received_aac_jni.so', ['nonet_received_aac_jni.c'], ['-lnonet_received_aac']),
            ]:
                self.run(abi + '-' + name, [compiler, '-std=c11', '-Wall', '-Wextra',
                    '-Wpedantic', '-Werror', '-shared', '-fPIC', '-Wl,-z,max-page-size=16384',
                    '-Wl,-soname,' + name, '-I', bundle / 'sources', '-I', include,
                    *[bundle / 'sources' / file for file in sources], '-L', libraries,
                    *links, '-o', libraries / name], work, environment)
            metadata[abi] = {name: library_info(libraries / name, spec,
                self.tools / 'llvm-readelf', self.recipe['libraries']) for name in self.recipe['libraries']}
        self.unchanged()
        manifest = dict(version=1, recipeSha256=common.digest(RECIPE),
            builderSha256=common.digest(Path(__file__)), nativeInputs=self.original_inputs,
            sourcePin=pin, ndkRevision=self.recipe['ndkRevision'],
            ndkPropertiesSha256=common.digest(self.ndk / 'source.properties'),
            abis=metadata, files=regular_inventory(bundle))
        common.write_json(bundle / 'manifest.json', manifest)
        verify(bundle, self.ndk)
        common.write_json(self.root / 'build-complete.json', dict(version=1,
            manifestSha256=common.digest(bundle / 'manifest.json')))
        return bundle


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--output', type=Path)
    mode.add_argument('--verify', type=Path)
    parser.add_argument('--ndk', type=Path, required=True)
    parser.add_argument('--ffmpeg-archive', type=Path)
    arguments = parser.parse_args()
    if arguments.verify:
        if arguments.ffmpeg_archive:
            parser.error('--ffmpeg-archive is only used by a new build')
        verify(arguments.verify, arguments.ndk)
        print(json.dumps(dict(verified=True, bundle=str(arguments.verify))))
    else:
        bundle = Builder(arguments.output, arguments.ndk).build(arguments.ffmpeg_archive)
        print(json.dumps(dict(complete=True, bundle=str(bundle))))


if __name__ == '__main__':
    main()
