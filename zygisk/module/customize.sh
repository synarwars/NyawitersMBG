#!/system/bin/sh
SKIPUNZIP=1
ui_print "- Installing NyawitersMBG Zygisk module"
if [ "$BOOTMODE" != true ]; then
  abort "! Install this module from the Magisk app."
fi
if [ "$IS64BIT" != true ]; then
  abort "! This build currently contains the arm64-v8a Zygisk binary only."
fi
unzip -o "$ZIPFILE" -x 'META-INF/*' -d "$MODPATH" >&2
[ -s "$MODPATH/zygisk/arm64-v8a.so" ] || abort "! Missing arm64 Zygisk binary."
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/zygisk/arm64-v8a.so" 0 0 0755
ui_print "- NyawitersMBG Zygisk module installed"
