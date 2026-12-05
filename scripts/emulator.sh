#!/usr/bin/env bash
# Run via `mise run emulator` to get this project's JDK and Android SDK.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?请使用 mise run emulator 启动}"
demo=false
data_args=()
avd=HiSugarLink_API_35
case "${1:-}" in
    '') ;;
    --demo)
        demo=true; avd=HiSugarLink_Demo_API_35; shift
        case "$#:${1:-}" in
            0:) ;;
            1:large|1:basic) data_args=(--preset "$1") ;;
            2:--csv)
                if [[ ! -f "$2" || ! -r "$2" ]]; then echo "无法读取演示 CSV：$2" >&2; exit 2; fi
                data_args=(--csv "$2") ;;
            *) echo '用法：mise run demo [large | basic | --csv 文件路径]' >&2; exit 2 ;;
        esac ;;
    *) echo '用法：mise run emulator 或 mise run demo' >&2; exit 2 ;;
esac
case "$(uname -m)" in
    arm64|aarch64) abi=arm64-v8a ;;
    x86_64|amd64) abi=x86_64 ;;
    *) echo '模拟器脚本仅支持 ARM64 和 x86_64 主机。' >&2; exit 1 ;;
esac

image="system-images;android-35;default;$abi"
emulator="$ANDROID_HOME/emulator/emulator"
adb="$ANDROID_HOME/platform-tools/adb"
packages=()
[[ -x "$emulator" ]] || packages+=(emulator)
[[ -x "$adb" ]] || packages+=(platform-tools)
[[ -f "$ANDROID_HOME/system-images/android-35/default/$abi/system.img" ]] || packages+=("$image")
if (( ${#packages[@]} )); then
    sdkmanager --sdk_root="$ANDROID_HOME" "${packages[@]}"
fi
if ! "$emulator" -list-avds | grep -Fx "$avd" >/dev/null; then
    avdmanager create avd --name "$avd" --package "$image" --device pixel_5 <<< 'no'
fi

./gradlew :app:assembleDebug

# AVD names can repeat across Android user homes (for example, a headless test run).
avd_home=${ANDROID_AVD_HOME:-${ANDROID_USER_HOME:-$HOME/.android}/avd}
avd_ini="$avd_home/$avd.ini"
if [[ ! -r "$avd_ini" ]]; then echo "找不到模拟器配置：$avd_ini。请检查 ANDROID_AVD_HOME。" >&2; exit 1; fi
disk_path=$(awk '/^path=/{sub(/^path=/, ""); sub(/\r$/, ""); print; exit}' "$avd_ini")
if [[ ! -d "$disk_path" ]]; then echo "模拟器配置里的数据目录不存在：$disk_path" >&2; exit 1; fi
expected_path=$(cd "$disk_path" && pwd -P)
target() {
    local serial name path
    while read -r serial; do
        name=$("$adb" -s "$serial" emu avd name 2>/dev/null | tr -d '\r' | awk 'NR==1 {print}') || continue
        [[ "$name" == "$avd" ]] || continue
        path=$("$adb" -s "$serial" emu avd path 2>/dev/null | tr -d '\r' | awk 'NR==1 {print}') || continue
        if [[ -d "$path" && $(cd "$path" && pwd -P) == "$expected_path" ]]; then printf '%s\n' "$serial"; return; fi
    done < <("$adb" devices | awk '$1 ~ /^emulator-[0-9]+$/ && $2 == "device" {print $1}')
}

"$adb" start-server
serial=$(target)
pid=''
meter_pid=''
cleanup() {
    if [[ -n "$meter_pid" ]]; then kill "$meter_pid" 2>/dev/null || true; wait "$meter_pid" 2>/dev/null || true; fi
    if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM
if $demo; then
    radio_dir="${HSL_DEMO_RADIO_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hisugarlink/demo-radio}"
    (umask 077; mkdir -p "$radio_dir")
    if [[ -n "$serial" ]]; then echo "复用演示窗口 ${serial}，正在更新并打开糖记。"; fi
fi
if [[ -z "$serial" ]]; then
    if $demo; then
        # QEMU discovers netsim.ini, even on releases where netsimd supports numbered instances.
        # Give only the demo processes a private discovery directory, not the shared host radio.
        TMPDIR="$radio_dir" XDG_RUNTIME_DIR="$radio_dir" NETSIM_INSTANCE=0 "$emulator" -avd "$avd" -no-snapshot -crash-report-mode disabled &
    else
        "$emulator" -avd "$avd" &
    fi
    pid=$!
fi
deadline=$((SECONDS + 240))
while :; do
    if [[ -n "$pid" ]] && ! kill -0 "$pid" 2>/dev/null; then
        echo '模拟器提前退出，请检查上面的启动日志。' >&2; exit 1
    fi
    if [[ -n "$serial" && $("$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]]; then break; fi
    if (( SECONDS >= deadline )); then echo "等待 $avd 启动超时。" >&2; exit 1; fi
    sleep 2
    serial=$(target)
done

"$adb" -s "$serial" install -r app/build/outputs/apk/debug/app-debug.apk
if $demo; then
    "$adb" -s "$serial" shell cmd bluetooth_manager enable
    "$adb" -s "$serial" shell cmd bluetooth_manager wait-for-state:STATE_ON || {
        echo '演示模拟器的蓝牙未能开启。请使用带 netsim 蓝牙支持的新版 Android Emulator 后重试。' >&2; exit 1;
    }
fi
"$adb" -s "$serial" shell am start -W -n com.hiawui.hisugarlink/.MainActivity
if $demo; then
    echo '正在准备虚拟仪表（首次需要下载 Python 依赖）。看到广播就绪提示后，请在「血糖仪」中搜索。'
    # macOS Bash 3.2 treats a declared empty array as unset under nounset.
    TMPDIR="$radio_dir" XDG_RUNTIME_DIR="$radio_dir" uv run --script scripts/demo_meter.py --avd-ini "$avd_ini" --reuse ${data_args[@]+"${data_args[@]}"} &
    meter_pid=$!
    if [[ -z "$pid" ]]; then
        # Existing meter: returns immediately. Missing meter: this terminal hosts it.
        # In either case cleanup must never stop the emulator we borrowed.
        wait "$meter_pid"; meter_pid=''
        exit 0
    fi
    while kill -0 "$pid" 2>/dev/null && kill -0 "$meter_pid" 2>/dev/null; do sleep 1; done
    if ! kill -0 "$meter_pid" 2>/dev/null && kill -0 "$pid" 2>/dev/null; then
        # netsim can disconnect before the emulator window finishes shutting down.
        wait "$meter_pid"; meter_pid=''
        echo '演示无线连接已关闭。'
        exit 0
    fi
fi
if [[ -n "$pid" ]]; then
    if ! $demo; then echo '糖记已打开。关闭模拟器窗口即可退出；下次启动会保留应用数据。'; fi
    wait "$pid"
    pid=''
fi
