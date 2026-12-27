# Writes the saved firmware back to the endoscope. Run it with run-restore.bat; built by build.sh.
$ErrorActionPreference = 'Stop'
Add-Type -ReferencedAssemblies System.Windows.Forms, System.Drawing -TypeDefinition @'
// UVC camera control probe for Windows (embedded in uvc-probe.ps1; C# 5 so Windows PowerShell 5.1 compiles it).
// Lists a USB camera's standard controls and its vendor "extension unit" controls, and lets you
// read and write them one at a time, to find which one (if any) switches the camera's lights.
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;
using System.Text;
using System.Windows.Forms;

namespace UvcProbe {

    [ComImport, Guid("29840822-5B84-11D0-BD3B-00A0C911CE86"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface ICreateDevEnum {
        [PreserveSig] int CreateClassEnumerator([In] ref Guid clsid, out IEnumMoniker e, int flags);
    }

    [ComImport, Guid("55272A00-42CB-11CE-8135-00AA004BB851"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IPropertyBag {
        [PreserveSig] int Read([MarshalAs(UnmanagedType.LPWStr)] string name, [MarshalAs(UnmanagedType.Struct)] out object val, IntPtr log);
        [PreserveSig] int Write([MarshalAs(UnmanagedType.LPWStr)] string name, [In, MarshalAs(UnmanagedType.Struct)] ref object val);
    }

    [ComImport, Guid("C6E13360-30AC-11d0-A18C-00A0C9118956"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAMVideoProcAmp {
        [PreserveSig] int GetRange(int prop, out int min, out int max, out int step, out int def, out int flags);
        [PreserveSig] int Set(int prop, int value, int flags);
        [PreserveSig] int Get(int prop, out int value, out int flags);
    }

    [ComImport, Guid("C6E13370-30AC-11d0-A18C-00A0C9118956"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAMCameraControl {
        [PreserveSig] int GetRange(int prop, out int min, out int max, out int step, out int def, out int flags);
        [PreserveSig] int Set(int prop, int value, int flags);
        [PreserveSig] int Get(int prop, out int value, out int flags);
    }

    [StructLayout(LayoutKind.Sequential)]
    struct KsTopologyConnection { public uint FromNode, FromNodePin, ToNode, ToNodePin; }

    [ComImport, Guid("720D4AC0-7533-11D0-A5D6-28DB04C10000"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IKsTopologyInfo {
        [PreserveSig] int get_NumCategories(out uint n);
        [PreserveSig] int get_Category(uint i, out Guid g);
        [PreserveSig] int get_NumConnections(out uint n);
        [PreserveSig] int get_ConnectionInfo(uint i, out KsTopologyConnection c);
        [PreserveSig] int get_NodeName(uint i, IntPtr name, uint size, out uint needed);
        [PreserveSig] int get_NumNodes(out uint n);
        [PreserveSig] int get_NodeType(uint i, out Guid g);
        [PreserveSig] int CreateNodeInstance(uint i, [In] ref Guid iid, out IntPtr obj);
    }

    [ComImport, Guid("28F54685-06FD-11D2-B27A-00A0C9223196"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IKsControl {
        [PreserveSig] int KsProperty(IntPtr prop, uint propLen, IntPtr data, uint dataLen, out uint returned);
        [PreserveSig] int KsMethod(IntPtr method, uint methodLen, IntPtr data, uint dataLen, out uint returned);
        [PreserveSig] int KsEvent(IntPtr evt, uint evtLen, IntPtr data, uint dataLen, out uint returned);
    }

    /** A camera found through DirectShow. */
    class Camera {
        public string Name, Path;
        public IMoniker Moniker;
        public override string ToString() { return Name; }
        public int Vid { get { return Hex("vid_"); } }
        public int Pid { get { return Hex("pid_"); } }
        int Hex(string key) {
            int i = (Path ?? "").ToLowerInvariant().IndexOf(key);
            if (i < 0) return -1;
            try { return Convert.ToInt32(Path.Substring(i + 4, 4), 16); } catch { return -1; }
        }
    }

    /** One vendor extension unit from the camera's USB descriptor. */
    class ExtensionUnit {
        public int UnitId;
        public Guid Code;
        public byte[] Controls = new byte[0];
        public bool Has(int selector) {
            int bit = selector - 1;
            return bit / 8 < Controls.Length && (Controls[bit / 8] & (1 << (bit % 8))) != 0;
        }
    }

    static class Native {
        public static readonly Guid SystemDeviceEnum = new Guid("62BE5D10-60EB-11d0-BD3B-00A0C911CE86");
        public static readonly Guid VideoInputCategory = new Guid("860BB310-5D01-11d0-BD3B-00A0C911CE86");
        public static readonly Guid BaseFilter = new Guid("56a86895-0ad4-11ce-b03a-0020af0ba770");
        public static readonly Guid DevSpecificNode = new Guid("941C7AC0-C559-11D0-8A2B-00A0C9255AC1");
        public static readonly Guid UsbHubInterface = new Guid("F18A0E88-C30C-11D0-8815-00A0C906BED8");

        [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        public static extern IntPtr SetupDiGetClassDevs(ref Guid g, IntPtr enumerator, IntPtr parent, int flags);
        [DllImport("setupapi.dll", SetLastError = true)]
        public static extern bool SetupDiEnumDeviceInterfaces(IntPtr set, IntPtr info, ref Guid g, int index, ref SpDeviceInterfaceData data);
        [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        public static extern bool SetupDiGetDeviceInterfaceDetail(IntPtr set, ref SpDeviceInterfaceData data, IntPtr detail, int size, out int needed, IntPtr info);
        [DllImport("setupapi.dll")]
        public static extern bool SetupDiDestroyDeviceInfoList(IntPtr set);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        public static extern IntPtr CreateFile(string name, uint access, uint share, IntPtr sec, uint disposition, uint flags, IntPtr template);
        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern bool DeviceIoControl(IntPtr h, uint code, byte[] inBuf, int inSize, byte[] outBuf, int outSize, out int returned, IntPtr overlapped);
        [DllImport("kernel32.dll")]
        public static extern bool CloseHandle(IntPtr h);

        [StructLayout(LayoutKind.Sequential)]
        public struct SpDeviceInterfaceData { public int Size; public Guid Class; public int Flags; public IntPtr Reserved; }
    }

    static class Usb {
        const uint IoctlConnectionInfoEx = 0x220448;
        const uint IoctlDescriptorFromConnection = 0x220410;

        /** The configuration descriptor of the first connected device with this VID/PID, read through its hub. */
        public static byte[] ConfigDescriptor(int vid, int pid, StringBuilder log) {
            Guid hubGuid = Native.UsbHubInterface;
            IntPtr set = Native.SetupDiGetClassDevs(ref hubGuid, IntPtr.Zero, IntPtr.Zero, 0x12); // PRESENT | DEVICEINTERFACE
            if (set == new IntPtr(-1)) return null;
            try {
                for (int i = 0; ; i++) {
                    var d = new Native.SpDeviceInterfaceData();
                    d.Size = Marshal.SizeOf(d);
                    if (!Native.SetupDiEnumDeviceInterfaces(set, IntPtr.Zero, ref hubGuid, i, ref d)) break;
                    string path = DetailPath(set, d);
                    if (path == null) continue;
                    IntPtr h = Native.CreateFile(path, 0x40000000, 0x2, IntPtr.Zero, 3, 0, IntPtr.Zero);
                    if (h == new IntPtr(-1)) continue;
                    try {
                        for (int port = 1; port <= 32; port++) {
                            byte[] info = new byte[512];
                            BitConverter.GetBytes(port).CopyTo(info, 0);
                            int got;
                            if (!Native.DeviceIoControl(h, IoctlConnectionInfoEx, info, info.Length, info, info.Length, out got, IntPtr.Zero)) continue;
                            int v = BitConverter.ToUInt16(info, 12), p = BitConverter.ToUInt16(info, 14);
                            if (v != vid || p != pid) continue;
                            byte[] head = Request(h, port, 9);
                            if (head == null || head.Length < 4) continue;
                            int total = BitConverter.ToUInt16(head, 2);
                            byte[] all = Request(h, port, total);
                            if (all != null) { log.AppendLine("USB descriptor read through hub port " + port + " (" + all.Length + " bytes)"); return all; }
                        }
                    } finally { Native.CloseHandle(h); }
                }
            } finally { Native.SetupDiDestroyDeviceInfoList(set); }
            return null;
        }

        static string DetailPath(IntPtr set, Native.SpDeviceInterfaceData d) {
            int needed;
            Native.SetupDiGetDeviceInterfaceDetail(set, ref d, IntPtr.Zero, 0, out needed, IntPtr.Zero);
            if (needed <= 0) return null;
            IntPtr buf = Marshal.AllocHGlobal(needed);
            try {
                Marshal.WriteInt32(buf, IntPtr.Size == 8 ? 8 : 6); // cbSize of SP_DEVICE_INTERFACE_DETAIL_DATA_W
                if (!Native.SetupDiGetDeviceInterfaceDetail(set, ref d, buf, needed, out needed, IntPtr.Zero)) return null;
                return Marshal.PtrToStringUni(new IntPtr(buf.ToInt64() + 4));
            } finally { Marshal.FreeHGlobal(buf); }
        }

        static byte[] Request(IntPtr hub, int port, int length) {
            // USB_DESCRIPTOR_REQUEST: ConnectionIndex, then a setup packet (GET_DESCRIPTOR, configuration 0).
            byte[] buf = new byte[12 + length];
            BitConverter.GetBytes(port).CopyTo(buf, 0);
            buf[4] = 0x80; buf[5] = 6;
            buf[6] = 0; buf[7] = 2;
            BitConverter.GetBytes((ushort)length).CopyTo(buf, 10);
            int got;
            if (!Native.DeviceIoControl(hub, IoctlDescriptorFromConnection, buf, buf.Length, buf, buf.Length, out got, IntPtr.Zero)) return null;
            int n = Math.Max(0, got - 12);
            byte[] outp = new byte[n];
            Array.Copy(buf, 12, outp, 0, n);
            return outp;
        }

        /** Extension units in the video control interface, plus a readable dump of the units. */
        public static List<ExtensionUnit> Parse(byte[] cfg, StringBuilder log) {
            var units = new List<ExtensionUnit>();
            bool videoControl = false;
            int i = 0;
            while (i + 2 <= cfg.Length) {
                int len = cfg[i], type = cfg[i + 1];
                if (len < 2 || i + len > cfg.Length) break;
                if (type == 4 && len >= 9) videoControl = cfg[i + 5] == 0x0E && cfg[i + 6] == 1; // interface: video, control
                if (type == 0x24 && videoControl && len >= 3) {
                    int sub = cfg[i + 2];
                    if (sub == 2 && len >= 15) {
                        int size = cfg[i + 14];
                        log.AppendLine("Camera terminal " + cfg[i + 3] + ": controls " + Bytes(cfg, i + 15, Math.Min(size, len - 15)));
                    } else if (sub == 5 && len >= 8) {
                        int size = cfg[i + 7];
                        log.AppendLine("Processing unit " + cfg[i + 3] + ": controls " + Bytes(cfg, i + 8, Math.Min(size, len - 8)));
                    } else if (sub == 6 && len >= 24) {
                        var u = new ExtensionUnit();
                        u.UnitId = cfg[i + 3];
                        byte[] g = new byte[16];
                        Array.Copy(cfg, i + 4, g, 0, 16);
                        u.Code = new Guid(g);
                        int pins = cfg[i + 21];
                        int at = i + 22 + pins;
                        if (at < i + len) {
                            int size = cfg[at];
                            u.Controls = new byte[Math.Max(0, Math.Min(size, i + len - at - 1))];
                            Array.Copy(cfg, at + 1, u.Controls, 0, u.Controls.Length);
                        }
                        units.Add(u);
                        log.AppendLine("Extension unit " + u.UnitId + ": {" + u.Code + "}, " + cfg[i + 20] + " controls, bitmap " + Bytes(u.Controls, 0, u.Controls.Length));
                    }
                }
                i += len;
            }
            return units;
        }

        public static string Bytes(byte[] b, int start, int count) {
            var sb = new StringBuilder();
            for (int k = 0; k < count && start + k < b.Length; k++) sb.Append(b[start + k].ToString("X2")).Append(k + 1 < count ? " " : "");
            return sb.ToString();
        }
    }

    /** One extension unit control reached through a KS topology node. */
    class XuControl {
        public IKsControl Ks;
        public uint Node;
        public Guid Set;
        public int Selector, Length;
        public byte[] Original;
        public string Label { get { return "Unit " + Set.ToString().Substring(0, 8) + " sel " + Selector; } }

        const uint Get = 1, SetFlag = 2, Topology = 0x10000000;

        int Call(uint flags, byte[] data, out uint returned) {
            IntPtr prop = Marshal.AllocHGlobal(32);
            IntPtr buf = data == null || data.Length == 0 ? IntPtr.Zero : Marshal.AllocHGlobal(data.Length);
            try {
                Marshal.Copy(Set.ToByteArray(), 0, prop, 16);
                Marshal.WriteInt32(prop, 16, Selector);
                Marshal.WriteInt32(prop, 20, unchecked((int)(flags | Topology)));
                Marshal.WriteInt32(prop, 24, unchecked((int)Node));
                Marshal.WriteInt32(prop, 28, 0);
                if (buf != IntPtr.Zero) Marshal.Copy(data, 0, buf, data.Length);
                int hr = Ks.KsProperty(prop, 32, buf, data == null ? 0u : (uint)data.Length, out returned);
                if (buf != IntPtr.Zero && hr >= 0) Marshal.Copy(buf, data, 0, data.Length);
                return hr;
            } finally {
                Marshal.FreeHGlobal(prop);
                if (buf != IntPtr.Zero) Marshal.FreeHGlobal(buf);
            }
        }

        /** What Windows answers to a zero-length read: normally "more data" and the control's length. */
        public uint RawLength(out int hr) {
            uint returned;
            hr = Call(Get, null, out returned);
            return returned;
        }

        /** The control's length in bytes (Windows answers a zero-length read with it), or 0 if there's none. */
        public int QueryLength() {
            uint returned;
            int hr = Call(Get, null, out returned);
            if ((hr == unchecked((int)0x800700EA) || hr == unchecked((int)0x8007007A) || hr >= 0) && returned > 0 && returned <= 256) return (int)returned;
            return 0;
        }

        public byte[] Read(out int hr) {
            byte[] b = new byte[Length];
            uint returned;
            hr = Call(Get, b, out returned);
            return hr >= 0 ? b : null;
        }

        /** Sunplus's vendor unit: selectors 9-12 flash the firmware (fwupd sunplus-camera plugin). Never sent. */
        public static readonly Guid Sunplus = new Guid("63610682-5070-49ab-b8cc-b3855e8d221d");
        public bool Blocked { get { return Set == Sunplus && Selector >= 9 && Selector <= 12 && !Unlocked; } }
        /** Only the restore tool (Restore.cs) sets this, after the user types WRITE. The probe never does. */
        internal static bool Unlocked = false;

        public int Write(byte[] b) {
            if (Blocked) return unchecked((int)0x80070005); // access denied, nothing sent
            uint returned;
            return Call(SetFlag, b, out returned);
        }
    }

    public class ProbeForm : Form {
        ComboBox cameras = new ComboBox();
        FlowLayoutPanel rows = new FlowLayoutPanel();
        TextBox log = new TextBox();
        object filter;
        StringBuilder report = new StringBuilder();
        TextBox regStart = new TextBox { Width = 50, Text = "2001" };
        TextBox regEnd = new TextBox { Width = 50, Text = "20FF" };
        TextBox regDelay = new TextBox { Width = 40, Text = "0.25" };
        TextBox firstNumber = new TextBox { Width = 30, Text = "1" };
        TextBox batchSize = new TextBox { Width = 30, Text = "5" };
        volatile bool stopSweep, sweeping;
        object voice;
        readonly object voiceLock = new object();

        static readonly string[] AmpNames = { "Brightness", "Contrast", "Hue", "Saturation", "Sharpness", "Gamma", "ColorEnable", "WhiteBalance", "BacklightCompensation", "Gain", "PowerlineFrequency" };
        static readonly string[] CamNames = { "Pan", "Tilt", "Roll", "Zoom", "Exposure", "Iris", "Focus", "ScanMode", "Privacy" };

        public ProbeForm() {
            Text = "UVC control probe (find the light switch)";
            Width = 1000; Height = 760;
            var top = new FlowLayoutPanel { Dock = DockStyle.Top, Height = 132, Padding = new Padding(6) };
            cameras.Width = 360; cameras.DropDownStyle = ComboBoxStyle.DropDownList;
            var open = new Button { Text = "Probe camera", Width = 110 };
            open.Click += delegate { Probe(); };
            var copy = new Button { Text = "Copy report", Width = 110 };
            copy.Click += delegate { Clipboard.SetText(report.ToString() + "\r\n" + log.Text); Note("Report copied to the clipboard."); };
            var restore = new Button { Text = "Restore all", Width = 110 };
            restore.Click += delegate { RestoreAll(); };
            var hint = new Label {
                AutoSize = true, MaximumSize = new Size(960, 0),
                Text = "Watch the lights while you press buttons. Vendor (extension unit) controls are undocumented: change one at a time, " +
                       "press Restore if anything odd happens, and unplug/replug the camera to reset it.",
            };
            var dump = new Button { Text = "Read firmware", Width = 110 };
            dump.Click += delegate { DumpFirmware(); };
            var scan = new Button { Text = "Read registers", Width = 110 };
            scan.Click += delegate { ReadRegisters(); };
            var sweep = new Button { Text = "Start spoken sweep", Width = 130 };
            sweep.Click += delegate { Sweep(false); };
            var narrow = new Button { Text = "Check this number slowly", Width = 170 };
            narrow.Click += delegate { Sweep(true); };
            var stop = new Button { Text = "STOP", Width = 80 };
            stop.Click += delegate { stopSweep = true; };
            var voiceTest = new Button { Text = "Test voice", Width = 90 };
            voiceTest.Click += delegate { Say("One"); };
            top.Controls.AddRange(new Control[] { cameras, open, copy, restore, dump, Caption("Registers"), regStart, Caption("to"), regEnd,
                Caption("seconds each"), regDelay,
                Caption("registers per number"), batchSize, Caption("number"), firstNumber, voiceTest, scan, sweep, stop, narrow, hint });
            FormClosing += delegate { stopSweep = true; };
            rows.Dock = DockStyle.Fill; rows.AutoScroll = true; rows.FlowDirection = FlowDirection.TopDown; rows.WrapContents = false;
            log.Dock = DockStyle.Bottom; log.Height = 170; log.Multiline = true; log.ScrollBars = ScrollBars.Vertical; log.ReadOnly = true;
            log.Font = new Font("Consolas", 9);
            Controls.Add(rows); Controls.Add(log); Controls.Add(top);
            foreach (var c in ListCameras()) cameras.Items.Add(c);
            if (cameras.Items.Count > 0) cameras.SelectedIndex = 0; else Note("No cameras found.");
            for (int k = 0; k < cameras.Items.Count; k++) {
                if (cameras.Items[k].ToString().IndexOf("HD WebCam", StringComparison.OrdinalIgnoreCase) >= 0) cameras.SelectedIndex = k;
            }
        }

        void Note(string s) {
            if (IsDisposed) return;
            if (InvokeRequired) { try { BeginInvoke(new Action<string>(Note), s); } catch (InvalidOperationException) { } return; }
            log.AppendText(s + "\r\n");
        }

        internal static List<Camera> ListCameras() {
            var list = new List<Camera>();
            var devEnum = (ICreateDevEnum)Activator.CreateInstance(Type.GetTypeFromCLSID(Native.SystemDeviceEnum));
            Guid cat = Native.VideoInputCategory;
            IEnumMoniker e;
            if (devEnum.CreateClassEnumerator(ref cat, out e, 0) != 0 || e == null) return list;
            var m = new IMoniker[1];
            while (e.Next(1, m, IntPtr.Zero) == 0) {
                var cam = new Camera { Moniker = m[0], Name = "?", Path = "" };
                object bagObj;
                Guid bagId = typeof(IPropertyBag).GUID;
                m[0].BindToStorage(null, null, ref bagId, out bagObj);
                var bag = bagObj as IPropertyBag;
                if (bag != null) {
                    object v;
                    if (bag.Read("FriendlyName", out v, IntPtr.Zero) == 0) cam.Name = (string)v;
                    if (bag.Read("DevicePath", out v, IntPtr.Zero) == 0) cam.Path = (string)v;
                }
                list.Add(cam);
            }
            return list;
        }

        readonly List<XuControl> xus = new List<XuControl>();

        void Probe() {
            if (sweeping) { Note("Press STOP first."); return; }
            var cam = cameras.SelectedItem as Camera;
            if (cam == null) return;
            rows.Controls.Clear(); xus.Clear(); report.Clear();
            report.AppendLine("Camera: " + cam.Name);
            report.AppendLine("Path: " + cam.Path);
            report.AppendLine(string.Format("VID {0:X4} PID {1:X4}", cam.Vid, cam.Pid));
            try {
                Guid iid = Native.BaseFilter;
                cam.Moniker.BindToObject(null, null, ref iid, out filter);
            } catch (Exception ex) {
                Note("Couldn't open the camera (close OBS or other apps using it and try again): " + ex.Message);
                return;
            }
            Heading("Standard controls (UVC processing unit / camera terminal)");
            var amp = filter as IAMVideoProcAmp;
            if (amp != null) for (int p = 0; p < AmpNames.Length; p++) StandardRow(AmpNames[p], p, amp, null);
            var cc = filter as IAMCameraControl;
            if (cc != null) for (int p = 0; p < CamNames.Length; p++) StandardRow(CamNames[p], p, null, cc);

            Heading("Vendor controls (extension units)");
            byte[] cfg = cam.Vid >= 0 ? Usb.ConfigDescriptor(cam.Vid, cam.Pid, report) : null;
            List<ExtensionUnit> units = cfg != null ? Usb.Parse(cfg, report) : new List<ExtensionUnit>();
            if (cfg == null) report.AppendLine("Couldn't read the USB descriptor (try running PowerShell as administrator).");
            else report.AppendLine("Descriptor: " + Usb.Bytes(cfg, 0, cfg.Length));
            FindXuControls(units);
            if (xus.Count == 0) Note("No vendor controls answered. Standard controls above are all there is.");
            foreach (var x in xus) XuRow(x);
            Note("Probed " + cam.Name + ": " + xus.Count + " vendor controls. Press Copy report and paste it to Claude.");
        }

        void Heading(string s) {
            rows.Controls.Add(new Label { Text = s, AutoSize = true, Font = new Font(Font, FontStyle.Bold), Margin = new Padding(3, 12, 3, 3) });
        }

        void StandardRow(string name, int prop, IAMVideoProcAmp amp, IAMCameraControl cc) {
            int min, max, step, def, flags;
            int hr = amp != null ? amp.GetRange(prop, out min, out max, out step, out def, out flags) : cc.GetRange(prop, out min, out max, out step, out def, out flags);
            if (hr != 0) return;
            int cur, curFlags;
            if ((amp != null ? amp.Get(prop, out cur, out curFlags) : cc.Get(prop, out cur, out curFlags)) != 0) cur = def;
            int original = cur;
            report.AppendLine(string.Format("{0}: {1}..{2} step {3}, default {4}, now {5}", name, min, max, step, def, cur));
            var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false };
            var value = new Label { AutoSize = true, Width = 120 };
            Action<int> set = delegate(int v) {
                int r = amp != null ? amp.Set(prop, v, 2) : cc.Set(prop, v, 2); // 2 = manual
                int now, f;
                if ((amp != null ? amp.Get(prop, out now, out f) : cc.Get(prop, out now, out f)) != 0) now = v;
                value.Text = "now " + now;
                Note(name + " -> " + v + (r == 0 ? "" : string.Format(" (error 0x{0:X8})", r)));
            };
            value.Text = "now " + cur;
            row.Controls.Add(new Label { Text = name, Width = 170, TextAlign = ContentAlignment.MiddleLeft });
            row.Controls.Add(new Label { Text = min + ".." + max, Width = 90, TextAlign = ContentAlignment.MiddleLeft });
            row.Controls.Add(value);
            AddButton(row, "Min", delegate { set(min); });
            AddButton(row, "Max", delegate { set(max); });
            AddButton(row, "Default", delegate { set(def); });
            AddButton(row, "Original", delegate { set(original); });
            var box = new TextBox { Width = 70, Text = cur.ToString() };
            row.Controls.Add(box);
            AddButton(row, "Set", delegate { int v; if (int.TryParse(box.Text, out v)) set(v); });
            rows.Controls.Add(row);
            int origCopy = original;
            restoreActions.Add(delegate { if (amp != null) amp.Set(prop, origCopy, 2); else cc.Set(prop, origCopy, 2); });
        }

        readonly List<Action> restoreActions = new List<Action>();

        void FindXuControls(List<ExtensionUnit> units) {
            var topo = filter as IKsTopologyInfo;
            if (topo == null) { report.AppendLine("No KS topology on this filter."); return; }
            uint n;
            if (topo.get_NumNodes(out n) != 0) return;
            for (uint node = 0; node < n; node++) {
                Guid type;
                if (topo.get_NodeType(node, out type) != 0 || type != Native.DevSpecificNode) continue;
                Guid iid = typeof(IKsControl).GUID;
                IntPtr p;
                if (topo.CreateNodeInstance(node, ref iid, out p) != 0 || p == IntPtr.Zero) continue;
                var ks = (IKsControl)Marshal.GetObjectForIUnknown(p);
                Marshal.Release(p);
                report.AppendLine("Extension node " + node);
                foreach (var u in units) {
                    for (int sel = 1; sel <= Math.Max(16, u.Controls.Length * 8); sel++) {
                        var x = new XuControl { Ks = ks, Node = node, Set = u.Code, Selector = sel };
                        x.Length = x.QueryLength();
                        if (x.Length == 0) continue;
                        int hr;
                        x.Original = x.Read(out hr);
                        report.AppendLine(string.Format("  node {0} {{{1}}} selector {2}: {3} bytes{4}, now {5}", node, u.Code, sel, x.Length,
                            u.Has(sel) ? "" : " (not in bitmap)", x.Original != null ? Usb.Bytes(x.Original, 0, x.Length) : string.Format("unreadable 0x{0:X8}", hr)));
                        xus.Add(x);
                    }
                }
            }
        }

        void XuRow(XuControl x) {
            var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false };
            var value = new Label { Width = 230, TextAlign = ContentAlignment.MiddleLeft, Font = new Font("Consolas", 8.5f) };
            Action refresh = delegate {
                int hr;
                byte[] b = x.Read(out hr);
                value.Text = b != null ? Usb.Bytes(b, 0, Math.Min(b.Length, 16)) + (b.Length > 16 ? " ..." : "") : string.Format("unreadable 0x{0:X8}", hr);
            };
            Action<byte[]> write = delegate(byte[] b) {
                int hr = x.Write(b);
                Note(x.Label + " <- " + Usb.Bytes(b, 0, b.Length) + (hr >= 0 ? "" : string.Format(" (error 0x{0:X8})", hr)));
                refresh();
            };
            Func<int, byte[]> firstByte = delegate(int v) {
                byte[] b = x.Original != null ? (byte[])x.Original.Clone() : new byte[x.Length];
                b[0] = (byte)v;
                return b;
            };
            refresh();
            row.Controls.Add(new Label { Text = x.Label + " (" + x.Length + " B)" + (x.Blocked ? " flashing: blocked" : ""), Width = 200, TextAlign = ContentAlignment.MiddleLeft });
            row.Controls.Add(value);
            AddButton(row, "First=0", delegate { write(firstByte(0)); });
            AddButton(row, "First=1", delegate { write(firstByte(1)); });
            AddButton(row, "First=FF", delegate { write(firstByte(0xFF)); });
            AddButton(row, "Original", delegate { if (x.Original != null) write((byte[])x.Original.Clone()); });
            var box = new TextBox { Width = 150, Text = x.Original != null ? Usb.Bytes(x.Original, 0, x.Length) : "" };
            row.Controls.Add(box);
            AddButton(row, "Set hex", delegate {
                var parts = box.Text.Split(new[] { ' ', ',' }, StringSplitOptions.RemoveEmptyEntries);
                byte[] b = x.Original != null ? (byte[])x.Original.Clone() : new byte[x.Length];
                for (int k = 0; k < parts.Length && k < b.Length; k++) {
                    try { b[k] = Convert.ToByte(parts[k], 16); } catch { Note("Not hex: " + parts[k]); return; }
                }
                write(b);
            });
            rows.Controls.Add(row);
            if (x.Original != null) {
                byte[] orig = (byte[])x.Original.Clone();
                restoreActions.Add(delegate { x.Write(orig); });
            }
        }

        /**
         * Reads the camera's firmware (Sunplus SPI flash) read-only: point with selector 14 (4-byte address),
         * read 64 bytes with selector 22, as fwupd's sunplus-camera plugin verifies a flash. Read twice and
         * compared; the size is where the flash starts repeating. Saved to the desktop.
         */
        void DumpFirmware() {
            if (sweeping) { Note("Press STOP first."); return; }
            XuControl seek = null, chunk = null;
            foreach (var x in xus) {
                if (x.Set != XuControl.Sunplus) continue;
                if (x.Selector == 14 && x.Length == 4) seek = x;
                if (x.Selector == 22 && x.Length == 64) chunk = x;
            }
            if (seek == null || chunk == null) { Note("Press Probe camera first (needs the Sunplus unit's selectors 14 and 22)."); return; }
            const int Max = 512 * 1024;
            Cursor = Cursors.WaitCursor;
            try {
                byte[] a = ReadFlash(seek, chunk, Max, "first pass");
                if (a == null) return;
                int size = Max;
                for (int n = 16 * 1024; n < Max; n *= 2) {
                    bool same = true;
                    for (int k = 0; k < n && same; k++) same = a[k] == a[n + k];
                    if (same) { size = n; break; }
                }
                byte[] b = ReadFlash(seek, chunk, size, "second pass");
                if (b == null) return;
                int diff = 0;
                for (int k = 0; k < size; k++) if (a[k] != b[k]) diff++;
                if (diff > 0) { Note("The two passes differ in " + diff + " bytes: not saved. Try again with nothing else using the camera."); return; }
                byte[] img = new byte[size];
                Array.Copy(a, img, size);
                string name = string.Format("endoscope-firmware-{0:x4}-{1:x4}.bin", Cur().Vid, Cur().Pid);
                string path = System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), name);
                System.IO.File.WriteAllBytes(path, img);
                string hash;
                using (var sha = System.Security.Cryptography.SHA256.Create()) hash = BitConverter.ToString(sha.ComputeHash(img)).Replace("-", "").ToLowerInvariant();
                int blank = 0;
                foreach (byte v in img) if (v == 0xFF) blank++;
                string msg = string.Format("Firmware saved: {0} ({1} KB, {2}% blank), SHA-256 {3}", path, size / 1024, blank * 100 / size, hash);
                report.AppendLine(msg);
                Note(msg);
                Note("Send that file to Claude.");
            } finally {
                seek.Write(new byte[4]);
                Cursor = Cursors.Default;
            }
        }

        Camera Cur() { return cameras.SelectedItem as Camera ?? new Camera(); }

        byte[] ReadFlash(XuControl seek, XuControl chunk, int size, string what) {
            byte[] outp = new byte[size];
            for (int off = 0; off < size; off += 64) {
                int hr = seek.Write(BitConverter.GetBytes(off));
                byte[] c = hr >= 0 ? chunk.Read(out hr) : null;
                if (c == null) {
                    if (off == 0) { Note(string.Format("The camera didn't answer the firmware read (0x{0:X8}).", hr)); return null; }
                    // Past the end of the flash: keep what was read.
                    Note(string.Format("Read stopped at {0} KB (0x{1:X8}).", off / 1024, hr));
                    byte[] part = new byte[off];
                    Array.Copy(outp, part, off);
                    return part.Length >= size ? part : Pad(part, size);
                }
                Array.Copy(c, 0, outp, off, 64);
                if (off % 16384 == 0) { Text = string.Format("Reading firmware ({0}): {1} KB", what, off / 1024); Application.DoEvents(); }
            }
            Text = "UVC control probe (find the light switch)";
            return outp;
        }

        static byte[] Pad(byte[] b, int size) {
            byte[] o = new byte[size];
            Array.Copy(b, o, b.Length);
            return o;
        }

        static Label Caption(string s) { return new Label { Text = s, AutoSize = true, Margin = new Padding(6, 8, 0, 0) }; }

        /** Says [s] aloud without waiting. Loaded by name, so this compiles without System.Speech. */
        void Say(string s) {
            lock (voiceLock) {
                try {
                    if (voice == null) {
                        var asm = System.Reflection.Assembly.Load("System.Speech, Version=4.0.0.0, Culture=neutral, PublicKeyToken=31bf3856ad364e35");
                        voice = Activator.CreateInstance(asm.GetType("System.Speech.Synthesis.SpeechSynthesizer"));
                    }
                    voice.GetType().GetMethod("SpeakAsync", new[] { typeof(string) }).Invoke(voice, new object[] { s });
                } catch (Exception ex) { Note("No voice: " + ex.Message); }
            }
        }

        /** Waits for the voice to finish (at most 8 s, so a stuck voice can't hold the sweep up). */
        void WaitVoice() {
            for (int i = 0; i < 160 && !stopSweep; i++) {
                object v = voice;
                if (v == null || v.GetType().GetProperty("State").GetValue(v, null).ToString() == "Ready") return;
                System.Threading.Thread.Sleep(50);
            }
        }

        void Pause(int ms) {
            var w = System.Diagnostics.Stopwatch.StartNew();
            while (w.ElapsedMilliseconds < ms && !stopSweep) System.Threading.Thread.Sleep(15);
        }

        /** Selector 2 (register address) and 3 (its value) of the Sunplus unit, and the range typed in. */
        bool Registers(out XuControl addr, out XuControl data, out int from, out int to) {
            addr = null; data = null; from = 0; to = 0;
            foreach (var x in xus) {
                if (x.Set != XuControl.Sunplus) continue;
                if (x.Selector == 2 && x.Length == 2) addr = x;
                if (x.Selector == 3 && x.Length == 1) data = x;
            }
            if (addr == null || data == null) { Note("Press Probe camera first."); return false; }
            try { from = Convert.ToInt32(regStart.Text.Trim(), 16); to = Convert.ToInt32(regEnd.Text.Trim(), 16); } catch { from = -1; }
            if (from < 0 || to > 0xFFFF || to < from) { Note("Registers are hex, like 2000 to 20FF."); return false; }
            return true;
        }

        static int ReadReg(XuControl addr, XuControl data, int reg) {
            if (addr.Write(new[] { (byte)reg, (byte)(reg >> 8) }) < 0) return -1;
            int hr;
            byte[] b = data.Read(out hr);
            return b == null ? -1 : b[0];
        }

        static bool WriteReg(XuControl addr, XuControl data, int reg, int value) {
            return addr.Write(new[] { (byte)reg, (byte)(reg >> 8) }) >= 0 && data.Write(new[] { (byte)value }) >= 0;
        }

        /** Lists the range without changing anything. */
        void ReadRegisters() {
            XuControl addr, data; int from, to;
            if (sweeping || !Registers(out addr, out data, out from, out to)) return;
            var sb = new StringBuilder();
            for (int reg = from; reg <= to; reg++) {
                if ((reg - from) % 16 == 0) sb.Append(sb.Length > 0 ? "\r\n" : "").Append(reg.ToString("X4")).Append(":");
                int v = ReadReg(addr, data, reg);
                sb.Append(v < 0 ? " --" : " " + v.ToString("X2"));
            }
            report.AppendLine("Registers:\r\n" + sb);
            Note(sb.ToString());
        }

        /** The chip's reset registers (fwupd's soft reset) and its firmware download state: never written. */
        static bool SkipReg(int reg) { return (reg >= 0x2030 && reg <= 0x2034) || reg == 0x2501; }

        const int RestEvery = 15;

        /**
         * Opens the camera afresh and finds its register controls. The sweep does this on its own thread:
         * these COM objects belong to the thread that made them, so using the window's would block the window.
         */
        static bool OpenRegisters(int vid, int pid, out XuControl addr, out XuControl data) {
            addr = null; data = null;
            try {
                foreach (var cam in ListCameras()) {
                    if (cam.Vid != vid || cam.Pid != pid) continue;
                    object f;
                    Guid iid = Native.BaseFilter;
                    cam.Moniker.BindToObject(null, null, ref iid, out f);
                    var topo = f as IKsTopologyInfo;
                    uint n;
                    if (topo == null || topo.get_NumNodes(out n) != 0) continue;
                    for (uint node = 0; node < n; node++) {
                        Guid type, ksId = typeof(IKsControl).GUID;
                        IntPtr p;
                        if (topo.get_NodeType(node, out type) != 0 || type != Native.DevSpecificNode) continue;
                        if (topo.CreateNodeInstance(node, ref ksId, out p) != 0 || p == IntPtr.Zero) continue;
                        var ks = (IKsControl)Marshal.GetObjectForIUnknown(p);
                        Marshal.Release(p);
                        var a = new XuControl { Ks = ks, Node = node, Set = XuControl.Sunplus, Selector = 2 };
                        var d = new XuControl { Ks = ks, Node = node, Set = XuControl.Sunplus, Selector = 3 };
                        a.Length = a.QueryLength(); d.Length = d.QueryLength();
                        if (a.Length == 2 && d.Length == 1) { addr = a; data = d; return true; }
                    }
                }
            } catch (Exception) { } // unplugged, or not ready yet
            return false;
        }

        /**
         * Says a number, then flips a batch of registers (5) one after another, each put back before the next,
         * with a rest every 15 numbers. A blink of the lights during a number narrows it to that batch; one
         * register per number then finds the one. Runs on its own thread, so a camera that locks up can't
         * freeze the window; then it asks for a replug and carries on after the register that did it.
         */
        void Sweep(bool slow) {
            XuControl a0, d0; int from, to, first, batch;
            if (sweeping || !Registers(out a0, out d0, out from, out to)) return;
            double seconds;
            if (!double.TryParse(regDelay.Text, out seconds) || seconds < 0.05 || seconds > 30) seconds = 0.25;
            if (!int.TryParse(firstNumber.Text, out first) || first < 1) first = 1;
            if (!int.TryParse(batchSize.Text, out batch) || batch < 1) batch = 5;
            if (slow) {
                // The number stopped at and the one before it (stopping takes a moment), one register each.
                to = Math.Min(to, from + first * batch - 1);
                from += Math.Max(0, first - 2) * batch;
                if (to < from) { Note("There's no number " + first + " in this range."); return; }
                first = 1; batch = 1; seconds = 1.5;
            }
            int vid = Cur().Vid, pid = Cur().Pid;
            sweeping = true; stopSweep = false; askedFor = null;
            var t = new System.Threading.Thread(delegate() {
                try { SweepBatches(vid, pid, from, to, first, batch, (int)(seconds * 1000), !slow); }
                catch (Exception ex) { Note("Sweep failed: " + ex.Message); }
                finally { sweeping = false; }
            });
            t.IsBackground = true;
            t.SetApartmentState(System.Threading.ApartmentState.MTA);
            t.Start();
        }

        void SweepBatches(int vid, int pid, int from, int to, int first, int batch, int holdMs, bool keepNumber) {
            XuControl addr, data;
            if (!OpenRegisters(vid, pid, out addr, out data)) { Note("Couldn't open the camera for the sweep. Unplug it, plug it back in, press Probe camera."); return; }
            int numbers = (to - from) / batch + 1;
            Note(numbers + " numbers, " + batch + " registers each.");
            Say("Get ready. " + numbers + " numbers.");
            WaitVoice(); Pause(4000);
            int last = 0;
            for (int number = first; number <= numbers && !stopSweep; number++) {
                last = number;
                int start = from + (number - 1) * batch, stop = Math.Min(to, start + batch - 1);
                Note(number + " = registers " + start.ToString("X4") + " to " + stop.ToString("X4"));
                Say(number.ToString());
                for (int reg = start; reg <= stop && !stopSweep; reg++) {
                    if (SkipReg(reg)) continue;
                    string where = "number " + number;
                    int froze = reg;
                    bool alive = false;
                    // Says so if the camera hangs: the calls below may not return until it's unplugged.
                    using (new System.Threading.Timer(delegate { AskReplug(where, froze); }, null, holdMs + 4000, System.Threading.Timeout.Infinite)) {
                        int old = ReadReg(addr, data, reg);
                        if (old >= 0) {
                            WriteReg(addr, data, reg, old ^ 0xFF);
                            Pause(holdMs);
                            alive = WriteReg(addr, data, reg, old) && ReadReg(addr, data, reg) >= 0;
                        }
                    }
                    if (alive) { Pause(50); continue; }
                    if (stopSweep) break;
                    AskReplug(where, reg);
                    while (!stopSweep) {
                        Pause(1500);
                        if (OpenRegisters(vid, pid, out addr, out data) && ReadReg(addr, data, from) >= 0) break;
                    }
                    if (stopSweep) break;
                    Say("Camera is back. Carrying on."); WaitVoice(); Pause(2500); // lights blink at plug-in
                }
                WaitVoice(); Pause(300);
                if ((number - first + 1) % RestEvery == 0 && number < numbers && !stopSweep) { Say("Rest"); WaitVoice(); Pause(6000); }
            }
            // So "Check this number slowly" is ready to press.
            if (stopSweep && keepNumber && last > 0) try { BeginInvoke(new Action(delegate { firstNumber.Text = last.ToString(); })); } catch (InvalidOperationException) { }
            string end = stopSweep ? "Stopped at " + last : "Done";
            Note(end + ".");
            Say(end);
        }

        string askedFor;
        void AskReplug(string where, int reg) {
            string key = where + reg;
            if (askedFor == key || stopSweep) return; // once per freeze
            askedFor = key;
            Note("Camera frozen at " + where + ", register " + reg.ToString("X4") + ": unplug it and plug it back in.");
            Say("Camera froze at " + where + ". Unplug it, and plug it back in.");
        }

        void RestoreAll() {
            if (sweeping) { Note("Press STOP first."); return; }
            foreach (var a in restoreActions) { try { a(); } catch { } }
            Note("Restored every control to its value when probed.");
        }

        static void AddButton(Control row, string text, EventHandler click) {
            var b = new Button { Text = text, AutoSize = true };
            b.Click += click;
            row.Controls.Add(b);
        }
    }
}

// Writes a saved firmware copy back to the endoscope (Sunplus 1BCF:2082) and checks it. Same steps as fwupd's
// sunplus-camera plugin (written for the sister camera 1BCF:2CED). Compiled after UvcProbe.cs into restore.ps1.
namespace UvcProbe {

    /** The Sunplus vendor unit's controls, by selector. Results below 0 are errors. */
    public interface ILink {
        uint Length(int selector, out int hr);
        int Read(int selector, byte[] data);
        int Write(int selector, byte[] data);
        void Unlock(bool on);
    }

    class CameraLink : ILink {
        readonly IKsControl ks;
        readonly uint node;
        CameraLink(IKsControl ks, uint node) { this.ks = ks; this.node = node; }

        XuControl Control(int selector, int length) {
            return new XuControl { Ks = ks, Node = node, Set = XuControl.Sunplus, Selector = selector, Length = length };
        }
        public uint Length(int selector, out int hr) { return Control(selector, 0).RawLength(out hr); }
        public int Read(int selector, byte[] data) {
            int hr;
            byte[] b = Control(selector, data.Length).Read(out hr);
            if (b != null) Array.Copy(b, data, data.Length);
            return hr;
        }
        public int Write(int selector, byte[] data) { return Control(selector, data.Length).Write(data); }
        public void Unlock(bool on) { XuControl.Unlocked = on; }

        /** The one connected endoscope, or null with the reason. */
        public static CameraLink Open(int vid, int pid, out string why) {
            Camera found = null;
            foreach (var c in ProbeForm.ListCameras()) {
                if (c.Vid != vid || c.Pid != pid) continue;
                if (found != null) { why = "Two matching cameras are connected. Unplug the other one."; return null; }
                found = c;
            }
            if (found == null) { why = "The endoscope isn't connected (no camera " + vid.ToString("X4") + ":" + pid.ToString("X4") + ")."; return null; }
            object filter;
            try {
                Guid iid = Native.BaseFilter;
                found.Moniker.BindToObject(null, null, ref iid, out filter);
            } catch (Exception ex) { why = "Couldn't open the endoscope (close OBS, the probe and the Camera app): " + ex.Message; return null; }
            var topo = filter as IKsTopologyInfo;
            uint n;
            if (topo != null && topo.get_NumNodes(out n) == 0) {
                for (uint node = 0; node < n; node++) {
                    Guid type, iid = typeof(IKsControl).GUID;
                    IntPtr p;
                    if (topo.get_NodeType(node, out type) != 0 || type != Native.DevSpecificNode) continue;
                    if (topo.CreateNodeInstance(node, ref iid, out p) != 0 || p == IntPtr.Zero) continue;
                    var link = new CameraLink((IKsControl)Marshal.GetObjectForIUnknown(p), node);
                    Marshal.Release(p);
                    if (link.Control(22, 0).QueryLength() == 64) { why = null; return link; }
                }
            }
            why = "The endoscope opened, but its firmware controls didn't answer.";
            return null;
        }
    }

    public class Restorer {
        public const string GoodHash = "4ad945dd96938e9b4ae74051175b9c6afa21b1bef7865bc503bb581397780b42";
        const int Enable = 9, Data = 10, Checksum = 11, Finish = 12;
        readonly ILink link;
        readonly Action<string> say;
        readonly Func<string, string> ask;
        readonly Action<int> wait;

        public Restorer(ILink link, Action<string> say, Func<string, string> ask, Action<int> wait) {
            this.link = link; this.say = say; this.ask = ask; this.wait = wait;
        }

        class Failed : Exception { public Failed(string s) : base(s) { } }

        static void Check(int hr, string what) {
            if (hr < 0) throw new Failed(what + string.Format(" (error 0x{0:X8})", hr));
        }

        public static string Hash(byte[] b) {
            using (var sha = System.Security.Cryptography.SHA256.Create()) return BitConverter.ToString(sha.ComputeHash(b)).Replace("-", "").ToLowerInvariant();
        }

        byte[] ReadAll(int size) {
            byte[] all = new byte[size], c = new byte[64];
            for (int off = 0; off < size; off += 64) {
                Check(link.Write(14, BitConverter.GetBytes(off)), "Reading the firmware failed at " + off.ToString("X4"));
                Check(link.Read(22, c), "Reading the firmware failed at " + off.ToString("X4"));
                Array.Copy(c, 0, all, off, 64);
            }
            return all;
        }

        static int Differences(byte[] a, byte[] b) {
            int n = 0;
            for (int i = 0; i < a.Length; i++) if (a[i] != b[i]) n++;
            return n;
        }

        /** True once the camera holds exactly [image]. Nothing is written until every check passes and the user types WRITE. */
        public bool Run(byte[] image) {
            if (Hash(image) != GoodHash) { say("STOPPED: the firmware file isn't the good copy. Nothing was written."); return false; }
            say("Firmware file: it's the good copy.");
            int chunk;
            try {
                byte[] now = ReadAll(image.Length);
                if (Differences(now, ReadAll(image.Length)) > 0) throw new Failed("Two reads of the camera's firmware don't agree, so the connection isn't reliable");
                int diff = Differences(now, image);
                say("Camera's firmware now: " + (diff == 0 ? "same as the good copy." : diff + " bytes differ from the good copy."));
                int hr;
                uint len = link.Length(Data, out hr);
                say(string.Format("Write control: answers 0x{0:X8}, {1} bytes at a time.", hr, len));
                foreach (int sel in new[] { Enable, Checksum, Finish }) {
                    if (link.Length(sel, out hr) != 1) throw new Failed("Control " + sel + " isn't the expected size");
                }
                if (len < 8 || len > 4096 || image.Length % len != 0) throw new Failed("The write control didn't give a usable size");
                chunk = (int)len;
            } catch (Failed e) { say("STOPPED: " + e.Message + ". Nothing was written."); return false; }

            say("");
            say("All checks passed. Writing takes about a minute. DON'T UNPLUG the endoscope or close this window until it says so.");
            if (ask("Type WRITE and press Enter to start, or just press Enter to leave: ") != "WRITE") { say("Nothing was written."); return false; }
            while (true) {
                try {
                    link.Unlock(true);
                    WriteOnce(image, chunk);
                    say("SUCCESS: the camera's firmware was written and matches the good copy.");
                    return true;
                } catch (Failed e) {
                    say("PROBLEM: " + e.Message + ".");
                    if (link.Write(Enable, new byte[] { 0 }) < 0) say("The camera didn't answer when leaving write mode.");
                } finally { link.Unlock(false); }
                say("DON'T UNPLUG IT YET: the firmware may be half written.");
                if (ask("Type WRITE to try again (recommended), or just press Enter to stop: ") != "WRITE") { say("Stopped after a problem. Send Claude this text before unplugging."); return false; }
            }
        }

        void WriteOnce(byte[] image, int chunk) {
            Check(link.Write(Enable, new byte[] { 1 }), "Couldn't enter write mode");
            wait(200);
            byte[] state = new byte[1], address = { 0x01, 0x25 }; // download state, register 2501
            Check(link.Write(2, address), "Couldn't select the write state");
            Check(link.Read(3, state), "Couldn't read the write state");
            if (state[0] != 0) {
                Check(link.Write(2, address), "Couldn't select the write state");
                Check(link.Write(3, new byte[] { 0 }), "Couldn't clear the write state");
                wait(10);
            }
            byte sum = 0;
            for (int off = 0; off < image.Length; off += chunk) {
                byte[] part = new byte[chunk];
                Array.Copy(image, off, part, 0, chunk);
                Check(link.Write(Data, part), "Writing failed at " + off.ToString("X4"));
                foreach (byte v in part) sum ^= v;
                if (off % 8192 == 0) say("Writing: " + off / 1024 + " of " + image.Length / 1024 + " KB");
                wait(10);
            }
            wait(1000);
            byte[] got = new byte[1];
            Check(link.Read(Checksum, got), "Couldn't read the camera's checksum");
            if (got[0] != sum) throw new Failed(string.Format("The camera's checksum is {0:X2}, expected {1:X2}", got[0], sum));
            Check(link.Write(Finish, new byte[] { 1 }), "Couldn't finish the write");
            say("Written. Reading it back to check...");
            int diff = Differences(ReadAll(image.Length), image);
            if (diff > 0) throw new Failed("Read back: " + diff + " bytes are wrong");
        }

        public static void Main(string folder) {
            string logPath = System.IO.Path.Combine(folder, "restore-log.txt");
            Action<string> say = delegate(string s) {
                Console.WriteLine(s);
                try { System.IO.File.AppendAllText(logPath, s + "\r\n"); } catch (System.IO.IOException) { }
            };
            say("Endoscope firmware restore, " + DateTime.Now);
            string why;
            var link = CameraLink.Open(0x1BCF, 0x2082, out why);
            if (link == null) { say("STOPPED: " + why + " Nothing was written."); return; }
            byte[] image = System.IO.File.ReadAllBytes(System.IO.Path.Combine(folder, "endoscope-firmware-GOOD.bin"));
            var r = new Restorer(link, say, delegate(string q) { Console.Write(q); return (Console.ReadLine() ?? "").Trim(); }, System.Threading.Thread.Sleep);
            if (r.Run(image)) say("Now unplug the endoscope, wait 10 seconds, plug it back in and try the Windows Camera app.");
        }
    }
}
'@
[UvcProbe.Restorer]::Main($PSScriptRoot)
