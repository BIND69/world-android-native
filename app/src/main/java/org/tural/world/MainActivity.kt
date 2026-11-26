package org.tural.world

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val bgMain = Color.parseColor("#14171D")
    private val bgCard = Color.parseColor("#1C2029")
    private val bgInput = Color.parseColor("#252A36")
    private val textMain = Color.parseColor("#E2E8F0")
    private val textMuted = Color.parseColor("#94A3B8")
    private val accentBlue = Color.parseColor("#7DD3FC")
    private val accentMint = Color.parseColor("#6EE7B7")
    private val borderColor = Color.parseColor("#2D3342")

    private lateinit var engine: LanEngine
    private var multicastLock: WifiManager.MulticastLock? = null

    private var currentPeers: List<LanPeer> = emptyList()
    private var selectedPeerIp: String = ""

    private lateinit var ipStatusView: TextView
    private lateinit var peerSelectBtn: Button
    private lateinit var fileProgressView: TextView
    private lateinit var clipboardInput: EditText
    private lateinit var logView: TextView

    private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && selectedPeerIp.isNotEmpty()) {
            engine.sendFileUri(selectedPeerIp, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Включаем MulticastLock для стабильного приёма UDP-маяков от ПК
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("WorldLanLock").apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (_: Exception) {
        }

        engine = LanEngine(
            context = applicationContext,
            onPeersUpdated = { list -> runOnUiThread { renderPeers(list) } },
            onTextReceived = { sender, text ->
                runOnUiThread {
                    clipboardInput.setText(text)
                    copyToAndroidClipboard(text)
                    appendLog("[INFO] Получен текст от $sender и скопирован в буфер")
                }
            },
            onFileReceived = { _, fileName, sha ->
                runOnUiThread {
                    fileProgressView.text = "Получен: $fileName (SHA256: $sha)"
                    fileProgressView.setTextColor(accentMint)
                }
            },
            onProgress = { fileName, pct ->
                runOnUiThread {
                    fileProgressView.text = "Передача: $fileName — $pct%"
                    fileProgressView.setTextColor(accentBlue)
                }
            },
            onLog = { msg -> runOnUiThread { appendLog(msg) } }
        )

        setContentView(buildUi())
        engine.start()
        ipStatusView.text = "Локальный IP: ${engine.localIp}  •  WAN: Отключён"
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgMain)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }

        // 1. Шапка
        val headerCard = makeCard().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "World"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentBlue)
        })
        ipStatusView = TextView(this).apply {
            text = "Локальный IP: определение...  •  WAN: Отключён"
            textSize = 12f
            setTextColor(accentMint)
        }
        titleCol.addView(ipStatusView)
        headerCard.addView(titleCol)

        val scanBtn = makeButton("Поиск", bgInput, textMain).apply {
            setOnClickListener {
                engine.scanNow()
                ipStatusView.text = "Локальный IP: ${engine.localIp}  •  WAN: Отключён"
            }
        }
        headerCard.addView(scanBtn)
        root.addView(headerCard, cardMargins())

        // 2. Устройства в сети
        val peerCard = makeCard()
        peerCard.addView(sectionTitle("Устройства в локальной сети (нажмите для выбора)"))
        peerSelectBtn = makeButton("Поиск ПК в Wi-Fi сети (UDP 45454)...", bgInput, textMain).apply {
            setOnClickListener { cyclePeer() }
        }
        peerCard.addView(peerSelectBtn, topMargin(8))
        root.addView(peerCard, cardMargins())

        // 3. Передача файлов
        val fileCard = makeCard()
        fileCard.addView(sectionTitle("Передача файлов (TCP Stream)"))
        fileCard.addView(TextView(this).apply {
            text = "Входящие сохраняются в папку: Загрузки / World"
            textSize = 12f
            setTextColor(textMuted)
        }, topMargin(4))

        val sendFileBtn = makeButton("Выбрать и отправить файл на ПК", accentBlue, Color.parseColor("#0F172A"), bold = true).apply {
            setOnClickListener {
                if (selectedPeerIp.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Сначала выберите ПК в списке выше", Toast.LENGTH_SHORT).show()
                } else {
                    filePickerLauncher.launch(arrayOf("*/*"))
                }
            }
        }
        fileCard.addView(sendFileBtn, topMargin(10))

        fileProgressView = TextView(this).apply {
            text = "Готов к передаче по локальной сети"
            textSize = 12f
            setTextColor(textMuted)
        }
        fileCard.addView(fileProgressView, topMargin(8))
        root.addView(fileCard, cardMargins())

        // 4. Буфер обмена
        val clipCard = makeCard()
        clipCard.addView(sectionTitle("Локальный буфер обмена (Текст / Ссылки)"))
        clipboardInput = EditText(this).apply {
            hint = "Введите текст или вставьте ссылку для отправки на ПК..."
            setHintTextColor(textMuted)
            setTextColor(textMain)
            textSize = 14f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundRect(bgInput, 10)
        }
        clipCard.addView(clipboardInput, topMargin(8))

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val sendTxtBtn = makeButton("Отправить на ПК", accentMint, Color.parseColor("#0F172A"), bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val txt = clipboardInput.text.toString().trim()
                if (selectedPeerIp.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Сначала выберите ПК в сети", Toast.LENGTH_SHORT).show()
                } else if (txt.isNotEmpty()) {
                    engine.sendText(selectedPeerIp, txt)
                }
            }
        }
        val copyBtn = makeButton("В буфер телефона", bgInput, textMain).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val txt = clipboardInput.text.toString().trim()
                if (txt.isNotEmpty()) {
                    copyToAndroidClipboard(txt)
                    Toast.makeText(this@MainActivity, "Скопировано в буфер", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnRow.addView(sendTxtBtn)
        btnRow.addView(copyBtn)
        clipCard.addView(btnRow, topMargin(10))
        root.addView(clipCard, cardMargins())

        // 5. Журнал и авторство
        val logCard = makeCard()
        logCard.addView(sectionTitle("Журнал локальной сессии"))
        logView = TextView(this).apply {
            text = "Инициализация локального узла..."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(textMuted)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundRect(bgInput, 8)
        }
        logCard.addView(logView, topMargin(6))
        root.addView(logCard, cardMargins())

        root.addView(TextView(this).apply {
            text = "World v2.0 • Автор и издатель: Tural • Только LAN (RFC1918)"
            textSize = 11f
            setTextColor(textMuted)
            gravity = Gravity.END
        }, topMargin(4))

        scroll.addView(root)
        return scroll
    }

    private fun renderPeers(list: List<LanPeer>) {
        currentPeers = list
        if (list.isEmpty()) {
            selectedPeerIp = ""
            peerSelectBtn.text = "Нет активных ПК (проверьте Wi-Fi)"
            return
        }
        if (list.none { it.ip == selectedPeerIp }) {
            selectedPeerIp = list.first().ip
        }
        val active = list.first { it.ip == selectedPeerIp }
        peerSelectBtn.text = "[${active.os}] ${active.name} (${active.ip})"
    }

    private fun cyclePeer() {
        if (currentPeers.isEmpty()) {
            engine.scanNow()
            return
        }
        val idx = currentPeers.indexOfFirst { it.ip == selectedPeerIp }
        val next = currentPeers[(idx + 1) % currentPeers.size]
        selectedPeerIp = next.ip
        peerSelectBtn.text = "[${next.os}] ${next.name} (${next.ip})"
    }

    private fun copyToAndroidClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("World LAN", text))
    }

    private fun appendLog(line: String) {
        val lines = (logView.text.toString() + "\n" + line).lines().takeLast(6)
        logView.text = lines.joinToString("\n")
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = roundRect(bgCard, 14, borderColor)
    }

    private fun sectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        setTextColor(textMain)
    }

    private fun makeButton(label: String, bg: Int, fg: Int, bold: Boolean = false): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(fg)
        if (bold) setTypeface(null, Typeface.BOLD)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = roundRect(bg, 10)
    }

    private fun roundRect(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun cardMargins() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(12) }

    private fun topMargin(topDp: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(topDp) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        engine.stop()
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
    }
}
