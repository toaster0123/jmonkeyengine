#!/usr/bin/env bash
set -euo pipefail

platform="${1:?usage: run-comparison.sh desktop|ios reference-checkout}"
reference="$(cd "${2:?reference checkout required}" && pwd)"
target="$(pwd)"
adapter=jme3-screenshot-tests/portable-platforms
shared=jme3-screenshot-tests/jme3-screenshot-tests-shared/src/main/java/org/jmonkeyengine/screenshottests
report="$target/portable-screenshot-report"
if [[ "$reference" == "$target" || ! -d "$reference/$shared" ]]; then
  echo "Reference must be a distinct checkout supporting the shared screenshot suite" >&2
  exit 1
fi
if [[ "$platform" != desktop && "$platform" != ios ]]; then
  echo "Unknown platform: $platform" >&2
  exit 1
fi
output="$(mktemp -d)"
udid=
restore_adapter=false
installed_adapter=false
additions=()
cleanup() {
  if [[ -n "$udid" ]]; then
    xcrun simctl shutdown "$udid" >/dev/null 2>&1 || true
    xcrun simctl delete "$udid" >/dev/null 2>&1 || true
  fi
  if [[ "$installed_adapter" == true ]]; then
    rm -rf "$reference/$adapter"
  fi
  if [[ "$restore_adapter" == true ]]; then
    mv "$output/reference-original" "$reference/$adapter"
  fi
  for file in ${additions[@]+"${additions[@]}"}; do rm -f "$reference/$file"; done
  rm -rf "$output"
}
trap cleanup EXIT

if [[ -e "$reference/$adapter" ]]; then
  mv "$reference/$adapter" "$output/reference-original"
  restore_adapter=true
fi
mkdir -p "$reference/$adapter"
installed_adapter=true
cp "$target/$adapter/include.gradle" "$reference/$adapter/"
for module in common desktop ios; do
  mkdir "$reference/$adapter/$module"
  cp -R "$target/$adapter/$module/src" "$reference/$adapter/$module/"
  if [[ -f "$target/$adapter/$module/build.gradle" ]]; then
    cp "$target/$adapter/$module/build.gradle" "$reference/$adapter/$module/"
  fi
done
# Transition from a base predating the registry. Only add files that did not
# exist on the reference; never overwrite a scene or script from that revision.
if [[ ! -f "$reference/$shared/testframework/ScreenshotSuite.java" ]]; then
  for path in testframework/ScreenshotSuite.java scenarios/texture/ScenarioSingleChannelTexture.java; do
    if [[ ! -e "$reference/$shared/$path" ]]; then
      mkdir -p "$(dirname "$reference/$shared/$path")"
      cp "$target/$shared/$path" "$reference/$shared/$path"
      additions+=("$shared/$path")
    fi
  done
fi
mkdir -p "$report"

if [[ "$platform" == ios ]]; then
  xcrun simctl list devices available -j > "$report/devices.json"
  read -r runtime device_type < <(python3 - "$report/devices.json" "${JME_IOS_SCREENSHOT_RUNTIME:-}" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    devices = json.load(source)["devices"]
requested = sys.argv[2]
runtimes = [requested] if requested else sorted(
    (r for r in devices if ".iOS-" in r),
    key=lambda r: tuple(map(int, r.split(".iOS-")[1].split("-"))), reverse=True)
for runtime in runtimes:
    for device in devices.get(runtime, []):
        kind = device.get("deviceTypeIdentifier", "")
        if device.get("isAvailable", False) and ".iPhone-" in kind:
            print(runtime, kind)
            sys.exit(0)
sys.exit(f"No installed iPhone simulator was found for {requested or 'any available iOS runtime'}")
PY
  )
  printf 'iPhone simulator: %s (%s)\n' "$runtime" "$device_type"
  udid="$(xcrun simctl create "jME Screenshot Test $$" "$device_type" "$runtime")"
  xcrun simctl boot "$udid"
  xcrun simctl bootstatus "$udid" -b
fi

java_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -am "$1"; else printf '%s\n' "$1"; fi
}

reset_ios_app_cache() {
  # The simulator is created solely for these tests, but its app data container
  # survives process restarts. Keep screenshots in Documents and make each
  # scenario start without files from previous scenarios in the app cache.
  local container_id="${data##*/}"
  if [[ "${data%/*}" != */Containers/Data/Application ||
        ! "$container_id" =~ ^[[:xdigit:]-]{36}$ ||
        ! -d "$data" || -L "$data" || -L "$data/Library" ]]; then
    echo "::error::Refusing to reset cache outside the simulator app container" >&2
    return 1
  fi
  if [[ -e "$data/Library/Caches" || -L "$data/Library/Caches" ]]; then
    rm -rf -- "$data/Library/Caches"
  fi
}

run_ios_capture() {
  local capture_dir="$data/Documents/$1/$2/$3" log="$4" dest="$5"
  local attempt
  # Stop before touching the ephemeral app cache; simctl may return nonzero
  # when the previous capture process is already gone.
  xcrun simctl terminate "$udid" "$bundle" >/dev/null 2>&1 || true
  reset_ios_app_cache || return 2
  if SIMCTL_CHILD_JME_SCREENSHOT_DIFFUSE_NO_MIPS="${7:-0}" \
    SIMCTL_CHILD_JME_SCREENSHOT_FOG_DISABLED="${6:-0}" \
    SIMCTL_CHILD_JME_SCREENSHOT_OUTPUT="$capture_dir" SIMCTL_CHILD_JME_SCREENSHOT_TEST="$2" \
    SIMCTL_CHILD_JME_SCREENSHOT_SCENARIO="$3" xcrun simctl launch --terminate-running-process \
    --stdout="$log.stdout.log" --stderr="$log.stderr.log" "$udid" "$bundle"; then
    for ((attempt = 0; attempt < 45; attempt++)); do
      [[ ! -f "$capture_dir/complete" ]] || break
      if [[ -f "$log.stderr.log" ]] && grep -q 'libJGLIOS_EGL_INIT_FAILED' "$log.stderr.log"; then
        echo "::error::$1/$2/$3 could not initialize simulator graphics (see stderr)" >&2
        return 2
      fi
      sleep 1
    done
    if [[ -f "$capture_dir/complete" ]]; then
      mkdir -p "$(dirname "$dest")" && cp -R "$capture_dir" "$dest" || return 1
    fi
    xcrun simctl terminate "$udid" "$bundle" || true
    if [[ -f "$log.stderr.log" ]]; then
      grep -E 'LIBJGLIOS_GRAPHICS_BACKEND=|GL_RENDERER' "$log.stderr.log" || true
    fi
  fi
}

run_pass() (
  cd "$1"
  pass="$2"
  ./gradlew --no-daemon -I "$adapter/include.gradle" :screenshot-platform-desktop:prepareLauncher
  export MSYS2_ARG_CONV_EXCL='*'
  classpath="$(cat "$adapter/desktop/build/launcher-classpath.txt")"
  main=org.jmonkeyengine.screenshottests.testframework
  manifest="$output/$pass.tsv"
  java -cp "$classpath" "$main.ComparePlatformCaptures" list "$(java_path "$manifest")"
  if [[ "$platform" == ios ]]; then
    ./gradlew --no-daemon -I "$adapter/include.gradle" -Pscreenshot.ios=true \
      :screenshot-platform-ios:buildIosSimulatorApp
    app="$adapter/ios/build/ios-graal-simulator/JmeScreenshotTestsSim.app"
    bundle=org.jmonkeyengine.screenshottests.ios
    if [[ ! -f "$app/Info.plist" ]]; then
      echo "::error::$pass simulator app missing Info.plist at $app" >&2
      exit 1
    fi
    actual_bundle="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$app/Info.plist")"
    if [[ "$actual_bundle" != "$bundle" ]]; then
      echo "::error::$pass unexpected simulator bundle ID: $actual_bundle (expected $bundle)" >&2
      exit 1
    fi
    xcrun simctl install "$udid" "$app"
    data="$(xcrun simctl get_app_container "$udid" "$bundle" data)"
  fi
  java_flags=()
  comparison_java_flag=
  renderer=ANGLE_GLES3
  if [[ "$(uname -s)" == Darwin && "$platform" == desktop ]]; then
    # SDL owns the first thread in the capture process; keep AWT from starting AppKit.
    # The hosted runner can render OpenGL in software. The heavy PBR/terrain
    # captures need more headroom than the default desktop deadline.
    java_flags=(-XstartOnFirstThread -Djava.awt.headless=true -Djme.screenshot.timeoutSeconds=165)
    comparison_java_flag=-Djava.awt.headless=true
    # Use the desktop ANGLE libraries on the hosted macOS runner. Allow
    # explicit native GL for local diagnosis of renderer-specific differences.
    renderer="${JME_MAC_SCREENSHOT_RENDERER:-ANGLE_GLES3}"
    if [[ "$renderer" == ANGLE_GLES3 ]]; then
      export ANGLE_DEFAULT_PLATFORM=metal
    fi
  fi
  failures=0
  while IFS=$'\t' read -r test scenario; do
    scenario="${scenario%$'\r'}"
    dest="$output/$pass/$test/$scenario"
    log="$report/$pass-$test-$scenario"
    if [[ "$platform" == ios ]]; then
      local_capture_status=0
      run_ios_capture "$pass" "$test" "$scenario" "$log" "$dest" || local_capture_status=$?
      if [[ "$local_capture_status" == 2 ]]; then exit 1; fi
    else
      capture_flags=(${java_flags[@]+"${java_flags[@]}"})
      if [[ "$renderer" == LWJGL-OpenGL41 ]]; then
        # These two scenes exceeded the default macOS limit on Apple Software Renderer.
        # Give them extra time without changing scenes, pixels or comparison tolerances.
        case "$test" in
          org.jmonkeyengine.screenshottests.light.pbr.TestPBRLighting.testPBRLighting_LowRoughness|\
          org.jmonkeyengine.screenshottests.light.pbr.TestPBRSimple.testPBRSimple_WithRealtimeBaking)
            capture_flags+=(-Djme.screenshot.timeoutSeconds=420)
            ;;
        esac
      fi
      started=$SECONDS
      if ! java ${capture_flags[@]+"${capture_flags[@]}"} -cp "$classpath" "$main.DesktopPlatformCapture" \
           "$test" "$scenario" "$(java_path "$dest")" "$renderer" >"$log.log" 2>&1; then
        failures=$((failures + 1))
        echo "::error::$pass/$test/$scenario process failed after $((SECONDS - started))s (see capture log)" >&2
        continue
      fi
      printf '%s/%s/%s captured in %ss\n' "$pass" "$test" "$scenario" "$((SECONDS - started))"
    fi
    if [[ ! -f "$dest/complete" ]]; then
      failures=$((failures + 1))
      echo "::error::$pass/$test/$scenario did not finish (see capture logs)" >&2
    fi
  done < "$manifest"
  if [[ "$failures" != 0 ]]; then
    echo "$pass capture failed for $failures scenario(s); no completed reference comparison published" >&2
    exit 1
  fi
  mode="$([[ "$pass" == reference ]] && echo generate || echo compare)"
  status=0
  java ${comparison_java_flag:+"$comparison_java_flag"} -cp "$classpath" "$main.ComparePlatformCaptures" "$mode" "$(java_path "$output/$pass")" \
    "$(java_path "$output/baseline")" "$(java_path "$report/$pass")" 2>&1 | tee "$report/$pass.txt" || status=$?
  # Keep the original verdict. Extra captures after a Fog failure on either revision let us check
  # whether the same mesh produces the same pixels in fresh simulator processes.
  fog=org.jmonkeyengine.screenshottests.post.TestFog.testFog
  if [[ "$platform" == ios ]]; then
    for scenario in 0 1; do
      source="$output/$pass/$fog/$scenario/diagnostic-frames"
      if [[ -d "$source" && -f "$source/f2.png" ]]; then
        original="$report/fog-diagnostics/$pass/original/$scenario"
        mkdir -p "$original"
        cp "$source/"*.png "$original/"
      fi
    done
    # This comparison aid is never used to generate or compare expected PNGs.
    no_fog_log="$report/$pass-fog-disabled"
    no_fog="$report/fog-diagnostics/$pass/without-fog/0"
    if ! run_ios_capture "$pass-fog-disabled" "$fog" 0 "$no_fog_log" "$no_fog" 1 ||
        [[ ! -f "$no_fog/complete" ]]; then
      echo "::warning::Optional iOS capture without the Fog filter did not finish"
    fi
    no_mips_log="$report/$pass-fog-no-diffuse-mips"
    no_mips="$report/fog-diagnostics/$pass/without-diffuse-mipmaps/0"
    if ! run_ios_capture "$pass-fog-no-diffuse-mips" "$fog" 0 "$no_mips_log" "$no_mips" 0 1 ||
        [[ ! -f "$no_mips/complete" ]]; then
      echo "::warning::Optional iOS capture without diffuse mipmaps did not finish"
    fi
  fi
  if [[ "$status" != 0 && "$platform" == ios ]] &&
      grep -Fq "$fog: Images are different between scenarios." "$report/$pass.txt"; then
    for scenario in 0 1; do
      for repeat in 1 2; do
        trial="$pass-fog-repeat-$repeat"
        dest="$report/fog-diagnostics/$pass/$repeat/$scenario"
        log="$report/$trial-$scenario"
        if ! run_ios_capture "$trial" "$fog" "$scenario" "$log" "$dest" || [[ ! -f "$dest/complete" ]]; then
          echo "::warning::Fog repeat $repeat (scenario $scenario) did not finish"
        fi
      done
    done
  fi
  exit "$status"
)

run_pass "$reference" reference
run_pass "$target" target
