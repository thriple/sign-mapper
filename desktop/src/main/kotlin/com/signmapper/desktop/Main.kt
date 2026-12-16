package com.signmapper.desktop

import java.awt.BorderLayout
import java.awt.Desktop
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.datatransfer.DataFlavor
import java.io.File
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import javax.swing.UIManager
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.concurrent.thread

/**
 * Memap Desktop. With no arguments, a small window: pick a scan zip, a quality and Go.
 * For testing: `--cli <scan.zip> <output parent folder> [quick|good|best] [--no-train]`.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "--cli") return cli(args.drop(1))
    runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    SwingUtilities.invokeLater { Window().isVisible = true }
}

private fun cli(args: List<String>) {
    val zip = File(args[0])
    val out = File(args[1])
    val quality = args.getOrNull(2)?.takeIf { !it.startsWith("--") }?.let { Quality.valueOf(it.uppercase()) } ?: Quality.GOOD
    val trainer = if ("--no-train" in args) null else findTrainer()
    Pipeline(::println, {}, { false }).run(zip, out, quality, trainer)
}

/**
 * The bundled trainer: next to the app's jar (the installers put it there), or where the
 * memap.trainer system property says. Null if neither has it.
 */
fun findTrainer(): File? {
    System.getProperty("memap.trainer")?.let { return File(it).takeIf { f -> f.isFile } }
    val name = if (System.getProperty("os.name").startsWith("Windows")) "memap-splat-train.exe" else "memap-splat-train"
    val jar = runCatching { File(Pipeline::class.java.protectionDomain.codeSource.location.toURI()) }.getOrNull()
    return jar?.parentFile?.let { File(it, name) }?.takeIf { it.isFile }
}

private class Window : JFrame("Memap Desktop") {
    private val zipField = JTextField(32).apply { isEditable = false }
    private val outField = JTextField(32).apply { isEditable = false }
    private val quality = JComboBox(Quality.entries.map { it.label }.toTypedArray()).apply { selectedIndex = 1 }
    /** Most splats the trainer may make, in thousands (Brush's max-splats); set by the quality, adjustable. */
    private val splats = JSlider(100, 3000, Quality.GOOD.maxSplats / 1000).apply {
        majorTickSpacing = 500; minorTickSpacing = 100; paintTicks = true; snapToTicks = true
    }
    private val splatsLabel = JLabel()
    private val go = JButton("Make 3D view")
    private val cancel = JButton("Cancel").apply { isEnabled = false }
    private val openView = JButton("Open view").apply { isEnabled = false }
    private val showFolder = JButton("Show folder").apply { isEnabled = false }
    private val bar = JProgressBar(0, 1000)
    private val logArea = JTextArea(14, 60).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val trainer = findTrainer()
    @Volatile private var cancelled = false
    /** The last view made, and the zip it came from; kept while another run goes. */
    private var result: File? = null
    private var resultZip: File? = null

    init {
        defaultCloseOperation = EXIT_ON_CLOSE
        val form = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(10, 10, 4, 10) }
        fun row(y: Int, label: String, field: java.awt.Component, button: JButton?) {
            val c = GridBagConstraints().apply { gridy = y; insets = Insets(3, 3, 3, 3); anchor = GridBagConstraints.WEST }
            form.add(JLabel(label), c.apply { gridx = 0 })
            form.add(field, c.apply { gridx = 1; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 })
            if (button != null) form.add(button, c.apply { gridx = 2; fill = GridBagConstraints.NONE; weightx = 0.0 })
        }
        row(0, "Scan zip:", zipField, JButton("Choose…").apply { addActionListener { chooseZip() } })
        row(1, "Save to:", outField, JButton("Choose…").apply { addActionListener { chooseOut() } })
        row(2, "Splats:", quality, null)
        fun showSplats() {
            splatsLabel.text = "up to ${if (splats.value >= 1000) "%.1f million".format(splats.value / 1000f) else "${splats.value}k"}"
        }
        splats.addChangeListener { showSplats() }
        showSplats()
        quality.addActionListener { splats.value = Quality.entries[quality.selectedIndex].maxSplats / 1000 }
        row(3, "Splat limit:", splats, null)
        form.add(splatsLabel, GridBagConstraints().apply { gridx = 2; gridy = 3; insets = Insets(3, 3, 3, 3); anchor = GridBagConstraints.WEST })

        val buttons = JPanel().apply { add(go); add(cancel); add(openView); add(showFolder) }
        val top = JPanel(BorderLayout()).apply {
            add(form, BorderLayout.NORTH)
            add(buttons, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                border = BorderFactory.createEmptyBorder(0, 10, 0, 10)
                add(bar.apply { isStringPainted = true; string = "" })
            }, BorderLayout.SOUTH)
        }
        contentPane.add(top, BorderLayout.NORTH)
        contentPane.add(JScrollPane(logArea).apply { border = BorderFactory.createEmptyBorder(6, 10, 10, 10) }, BorderLayout.CENTER)

        go.addActionListener { start() }
        cancel.addActionListener { cancelled = true; cancel.isEnabled = false; log("Cancelling…") }
        openView.addActionListener { result?.let { open(File(it, "index.html")) } }
        showFolder.addActionListener { result?.let { open(it) } }

        // Drop a zip anywhere on the window.
        transferHandler = object : TransferHandler() {
            override fun canImport(s: TransferSupport) = s.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
            override fun importData(s: TransferSupport): Boolean {
                @Suppress("UNCHECKED_CAST")
                val f = (s.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>).firstOrNull() ?: return false
                setZip(f)
                return true
            }
        }
        logArea.transferHandler = transferHandler

        log("Drop a scan zip here, or choose one. On the phone: open the scan, Share, Save raw scan data to Downloads.")
        log(if (trainer != null) "Splats are trained on this computer's graphics card." else "Trainer not found: the view will use the splats trained on the phone, if the zip has them.")
        minimumSize = Dimension(640, 420)
        pack()
        setLocationRelativeTo(null)
    }

    private fun setZip(f: File) {
        zipField.text = f.path
        if (outField.text.isEmpty()) outField.text = f.absoluteFile.parent
    }

    private fun chooseZip() {
        val c = JFileChooser(zipField.text.takeIf { it.isNotEmpty() }?.let { File(it).parentFile })
        c.fileFilter = FileNameExtensionFilter("Memap scan zip", "zip")
        if (c.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) setZip(c.selectedFile)
    }

    private fun chooseOut() {
        val c = JFileChooser(outField.text.takeIf { it.isNotEmpty() }?.let(::File))
        c.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        if (c.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) outField.text = c.selectedFile.path
    }

    private fun start() {
        val zip = File(zipField.text)
        if (zipField.text.isEmpty() || !zip.isFile) { log("Choose a scan zip first."); return }
        val out = File(outField.text)
        val q = Quality.entries[quality.selectedIndex]
        val maxSplats = splats.value * 1000
        // Pressed again by mistake after a run: training takes long, so ask. The view already made stays.
        val made = result
        if (made != null && resultZip == zip.absoluteFile) {
            val again = JOptionPane.showConfirmDialog(
                this, "A 3D view of this scan was already made:\n${made.path}\n\nMake another one? It goes in a new folder.",
                "Make it again?", JOptionPane.YES_NO_OPTION,
            )
            if (again != JOptionPane.YES_OPTION) return
        }
        cancelled = false
        go.isEnabled = false; cancel.isEnabled = true
        bar.value = 0; bar.string = "0%"
        thread(name = "pipeline") {
            val outcome = runCatching {
                Pipeline(::log, { p -> SwingUtilities.invokeLater { bar.value = (p * 1000).toInt(); bar.string = "${(p * 100).toInt()}%" } }, { cancelled })
                    .run(zip, out, q, trainer, maxSplats)
            }
            SwingUtilities.invokeLater {
                outcome.onSuccess { result = it; resultZip = zip.absoluteFile; openView.isEnabled = true; showFolder.isEnabled = true }
                outcome.onFailure {
                    log(if (it is Pipeline.CancelledException) "Cancelled." else "Failed: ${it.message}")
                    bar.value = 0; bar.string = ""
                }
                go.isEnabled = true; cancel.isEnabled = false
            }
        }
    }

    private fun open(f: File) {
        runCatching { Desktop.getDesktop().open(f) }.onFailure { log("Couldn't open ${f.path}: ${it.message}") }
    }

    private fun log(s: String) {
        SwingUtilities.invokeLater { logArea.append(s + "\n"); logArea.caretPosition = logArea.document.length }
    }
}
