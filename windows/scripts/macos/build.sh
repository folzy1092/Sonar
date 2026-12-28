#!/bin/bash
# Локальная проверочная сборка, без публикации и без доступа к ключам выпуска.
# Запуск из windows: bash scripts/macos/build.sh [--universal] [--debug]
set -euo pipefail
cd "$(dirname "$0")/../.."
[[ "$(uname -s)" == Darwin ]] || { echo 'Сборка доступна на macOS' >&2; exit 1; }

export MACOSX_DEPLOYMENT_TARGET=14.0
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$PWD/src-tauri/target-check}"
mkdir -p "$CARGO_TARGET_DIR"
CARGO_TARGET_DIR="$(cd "$CARGO_TARGET_DIR" && pwd -P)"
base="$CARGO_TARGET_DIR"
profile=release
arch="$(uname -m)"
args=(--ci --bundles app --no-sign)
for option in "$@"; do
  case "$option" in
    --debug) profile=debug; args+=(--debug) ;;
    --universal) base="$CARGO_TARGET_DIR/universal-apple-darwin"; arch=universal; args+=(--target universal-apple-darwin) ;;
    *) echo "Неизвестный параметр $option" >&2; exit 2 ;;
  esac
done

npm run tauri -- build "${args[@]}"
bundle="$base/$profile/bundle"
app="$bundle/macos/Sonar.app"
plist="$app/Contents/Info.plist"
[[ "$(plutil -extract CFBundleIdentifier raw "$plist")" == com.folzy.sonar ]]
[[ "$(plutil -extract LSMinimumSystemVersion raw "$plist")" == "$MACOSX_DEPLOYMENT_TARGET" ]]
version="$(plutil -extract CFBundleShortVersionString raw "$plist")"
binary="Contents/MacOS/$(plutil -extract CFBundleExecutable raw "$plist")"
if [[ ! -s "$app/$binary" || ! -x "$app/$binary" ]]; then
  echo 'В Sonar.app нет исполняемого файла' >&2
  exit 1
fi
# В разных версиях Xcode lipo по-разному разбирает список после -verify_arch.
targets=("$arch")
if [[ "$arch" == universal ]]; then targets=(arm64 x86_64); fi
for cpu in "${targets[@]}"; do
  lipo "$app/$binary" -verify_arch "$cpu"
  if ! otool -arch "$cpu" -hv "$app/$binary" | grep -qw EXECUTE; then
    echo "В Sonar.app нет исполняемого Mach-O для $cpu" >&2
    exit 1
  fi
done
lipo -archs "$app/$binary"
codesign --force --sign - --timestamp=none "$app"
codesign --verify --deep --strict "$app"

temp="$(mktemp -d "${TMPDIR:-/tmp}/sonar-build.XXXXXXXX")"
mounted=0
cleanup() {
  if (( mounted )); then hdiutil detach "$temp/mounted" -quiet || return 1; fi
  rm -rf -- "$temp"
}
trap cleanup EXIT
mkdir -p "$temp/image" "$temp/mounted" "$temp/unpacked"
ditto "$app" "$temp/image/Sonar.app"
ln -s /Applications "$temp/image/Applications"
# В CI проверяем формат Tauri на том же приложении. Этот файл не подписан ключом обновлений.
COPYFILE_DISABLE=1 tar -czf "$temp/Sonar.app.tar.gz" -C "$temp/image" Sonar.app
tar -xzf "$temp/Sonar.app.tar.gz" -C "$temp/unpacked"
codesign --verify --deep --strict "$temp/unpacked/Sonar.app"
cmp "$app/$binary" "$temp/unpacked/Sonar.app/$binary"

hdiutil create -quiet -volname Sonar -fs HFS+ -format UDZO -srcfolder "$temp/image" "$temp/Sonar.dmg"
hdiutil verify -quiet "$temp/Sonar.dmg"
hdiutil attach -quiet -readonly -nobrowse -noautoopen -mountpoint "$temp/mounted" "$temp/Sonar.dmg"
mounted=1
[[ "$(readlink "$temp/mounted/Applications")" == /Applications ]]
codesign --verify --deep --strict "$temp/mounted/Sonar.app"
cmp "$app/$binary" "$temp/mounted/Sonar.app/$binary"
hdiutil detach -quiet "$temp/mounted"
mounted=0

mkdir -p "$bundle/dmg"
image="$bundle/dmg/Sonar_${version}_${arch}.dmg"
mv "$temp/Sonar.dmg" "$image"
printf 'Проверены приложение и образ\n%s\n%s\n' "$app" "$image"
shasum -a 256 "$image"
cp "$temp/Sonar.app.tar.gz" Sonar.app.tar.gz
