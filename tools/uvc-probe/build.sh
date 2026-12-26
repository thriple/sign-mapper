#!/bin/sh
# Rebuilds uvc-probe.ps1 from UvcProbe.cs (the .ps1 is what users run; keep the two in step).
cd "$(dirname "$0")" && sed -n '1,6p' uvc-probe.ps1 > .head && { cat .head; cat UvcProbe.cs; printf "'@\n[System.Windows.Forms.Application]::EnableVisualStyles()\n[System.Windows.Forms.Application]::Run((New-Object UvcProbe.ProbeForm))\n"; } > .new && mv .new uvc-probe.ps1 && rm .head
