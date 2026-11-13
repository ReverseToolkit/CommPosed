# Extract the directory path and change directory
MODDIR="${0%/*}"
cd "$MODDIR" || exit 1

# Toybox unshare rejects --propagation, and its mount cannot set rslave.
# Without a slave mount namespace the daemon's resource-cache bind would
# propagate back to init. Prefer a busybox that implements the flag.
start_with() {
  busybox_bin=$1
  shift
  "$busybox_bin" unshare --propagation slave -m "$MODDIR/daemon" --system-server-max-retry=3 "$@" &
}

for candidate in \
  /data/adb/ksu/bin/busybox \
  /data/adb/magisk/busybox \
  /data/adb/ap/bin/busybox
do
  if [ -x "$candidate" ]; then
    start_with "$candidate" "$@"
    exit 0
  fi
done

log -p e -t CommPosed "daemon not started: busybox unshare --propagation is required"
exit 1
