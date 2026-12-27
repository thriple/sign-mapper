#!/bin/sh
# Rebuilds uvc-probe.ps1 (UvcProbe.cs) and restore.ps1 (UvcProbe.cs + Restore.cs). The .ps1 files are what users run.
cd "$(dirname "$0")" || exit 1
sed -n '1,6p' uvc-probe.ps1 > .head
{ cat .head UvcProbe.cs; printf "'@\n[System.Windows.Forms.Application]::EnableVisualStyles()\n[System.Windows.Forms.Application]::Run((New-Object UvcProbe.ProbeForm))\n"; } > .new && mv .new uvc-probe.ps1
{ printf "# Writes the saved firmware back to the endoscope. Run it with run-restore.bat; built by build.sh.\n"; sed -n '5,6p' .head; cat UvcProbe.cs Restore.cs; printf "'@\n[UvcProbe.Restorer]::Main(\$PSScriptRoot)\n"; } > restore.ps1
rm .head
