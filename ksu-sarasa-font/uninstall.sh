#!/system/bin/sh
rm -rf /data/fonts/nothingkit
resetprop -p --delete persist.sys.nk_font 2>/dev/null || setprop persist.sys.nk_font ""
