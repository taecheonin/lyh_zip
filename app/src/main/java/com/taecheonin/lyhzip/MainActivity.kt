package com.taecheonin.lyhzip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private var pendingAction: (() -> Unit)? = null

    private val pickFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) withStoragePermission { showMenu(uris) } }

    private val storagePermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val action = pendingAction
        pendingAction = null
        if (result.values.all { it }) {
            action?.invoke()
        } else {
            status.text = "저장 권한이 없어서 파일을 저장할 수 없습니다. 설정 > 앱 > 이영훈닷컴ZIP 에서 저장소 권한을 허용해 주세요."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        findViewById<Button>(R.id.pickButton).setOnClickListener {
            if (ZipTools.needsStoragePermission()) {
                // Android 9 이하: 파일과 폴더를 한 화면에서 함께 고르는 탐색기를 연다
                selected.clear()
                withStoragePermission { browseFolder(startDir()) }
            } else {
                pickFiles.launch(arrayOf("*/*"))
            }
        }
        findViewById<Button>(R.id.bluetoothButton).setOnClickListener { showZipsToSend() }
        findViewById<Button>(R.id.shareManageButton).setOnClickListener {
            showShareManager()
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        val uris = urisFrom(intent)
        // file:// 로 넘어온 경우를 위해 읽기 권한을 먼저 확인한다 (Android 9 이하)
        if (uris.isNotEmpty()) withStoragePermission { showMenu(uris) }
    }

    private fun urisFrom(intent: Intent?): List<Uri> {
        intent ?: return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
    }

    /**
     * 선택한 파일이 전부 압축 파일이면 "압축풀기", 그 외에는 "압축하기" 메뉴를 보여준다.
     * 압축 파일 판단(파일 내용 확인)은 백그라운드에서 한다.
     */
    private fun showMenu(uris: List<Uri>) {
        worker.execute {
            val info = runCatching {
                val allZip = uris.all { ZipTools.isZip(applicationContext, it) }
                val title = if (uris.size == 1) ZipTools.displayName(applicationContext, uris[0])
                else "${uris.size}개 파일"
                Triple(allZip, title, if (allZip) "${ZipTools.FOLDER_NAME} 압축풀기" else "${ZipTools.FOLDER_NAME} 압축하기")
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                info.onFailure { e ->
                    status.text = "파일을 읽을 수 없습니다: ${e.message ?: e.javaClass.simpleName}"
                }.onSuccess { (allZip, title, label) ->
                    val guide = when {
                        allZip && uris.size == 1 ->
                            "압축 파일입니다. 누르면 Download/${ZipTools.FOLDER_NAME}/[파일명]/ 폴더에 풀립니다."
                        allZip -> "압축 파일 ${uris.size}개입니다. 누르면 각각 풀립니다."
                        else -> "누르면 Download/${ZipTools.FOLDER_NAME}/ 에 ZIP 파일로 압축됩니다."
                    }
                    // 안내 문장(여러 줄) + 메뉴 한 줄을 함께 보여준다
                    var dialog: AlertDialog? = null
                    val content = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(56, 16, 56, 0)
                        addView(TextView(this@MainActivity).apply {
                            text = guide
                            textSize = 14f
                            setTextColor(0xFF555555.toInt())
                        })
                        addView(TextView(this@MainActivity).apply {
                            text = label
                            textSize = 18f
                            setPadding(0, 40, 0, 40)
                            setOnClickListener {
                                dialog?.dismiss()
                                withStoragePermission { runJob(allZip, uris) }
                            }
                        })
                    }
                    dialog = AlertDialog.Builder(this)
                        .setTitle(title)
                        .setView(content)
                        .setNegativeButton("취소", null)
                        .create()
                    dialog.show()
                }
            }
        }
    }

    private fun withStoragePermission(action: () -> Unit) {
        if (!ZipTools.needsStoragePermission()) {
            action()
            return
        }
        val perms = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val granted = perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) {
            action()
        } else {
            pendingAction = action
            storagePermission.launch(perms)
        }
    }

    private fun runJob(extract: Boolean, uris: List<Uri>) {
        if (extract) {
            runTask(
                { uris.joinToString("\n") { ZipTools.extract(applicationContext, it) } },
                "압축을 풀었습니다\n"
            )
        } else {
            runTask({ ZipTools.compress(applicationContext, uris) }, "압축했습니다\n")
        }
    }

    /** 백그라운드에서 작업을 실행하고 결과 경로를 화면에 보여준다. */
    private fun runTask(task: () -> String, successPrefix: String) {
        status.text = "처리 중입니다..."
        worker.execute {
            val result = runCatching(task)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                result.onSuccess { path ->
                    status.text = successPrefix + path
                    Toast.makeText(this, "완료", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    status.text = "실패: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private fun startDir(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    /** 폴더 탐색기에서 고른 항목들 (폴더를 옮겨 다녀도 유지된다). */
    private val selected = LinkedHashSet<File>()

    /**
     * 폴더 탐색기: 목록의 폴더 이름을 누르면 바로 들어가고, 체크박스로 폴더·파일을 여러 개 고른다.
     * 고른 항목은 폴더를 옮겨 다녀도 유지되고, [선택 압축]으로 한 번에 압축한다.
     */
    private fun browseFolder(dir: File) {
        val all = dir.listFiles()
        if (all == null) {
            status.text = "이 폴더를 열 수 없습니다: ${dir.absolutePath}"
            return
        }
        val items = all.sortedWith(compareBy({ !it.isDirectory }, { it.name }))
        val list = ListView(this).apply {
            adapter = ItemAdapter(items)
            setOnItemClickListener { _, _, position, _ ->
                val item = items[position]
                if (item.isDirectory) {
                    dialogRef?.dismiss()
                    browseFolder(item)
                } else {
                    if (!selected.remove(item)) selected.add(item)
                    (adapter as BaseAdapter).notifyDataSetChanged()
                }
            }
        }
        val parent = dir.parentFile
        val dialog = AlertDialog.Builder(this)
            .setTitle("${dir.absolutePath}\n고른 항목 ${selected.size}개")
            .setView(list)
            .setPositiveButton("선택 압축") { _, _ ->
                if (selected.isEmpty()) {
                    status.text = "고른 항목이 없습니다"
                    browseFolder(dir)
                } else {
                    val picked = selected.toList()
                    selected.clear()
                    withStoragePermission {
                        runTask({ ZipTools.compressSelection(applicationContext, picked) }, "압축했습니다\n")
                    }
                }
            }
            .setNegativeButton("취소", null)
            .apply {
                if (parent != null) setNeutralButton("상위 폴더") { _, _ -> browseFolder(parent) }
            }
            .create()
        dialogRef = dialog
        dialog.show()
    }

    /** 지금 열려 있는 탐색기 대화상자 (폴더 이름을 누를 때 닫고 이동하기 위해). */
    private var dialogRef: AlertDialog? = null

    /** 한 줄 = 체크박스 + 이름. 체크박스는 선택, 이름은 폴더면 들어가기·파일이면 선택을 뜻한다. */
    private inner class ItemAdapter(private val items: List<File>) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): File = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(24, 12, 24, 12)
                addView(CheckBox(this@MainActivity))
                addView(TextView(this@MainActivity).apply {
                    textSize = 16f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { marginStart = 16 }
                })
            }
            val item = items[position]
            val checkBox = row.getChildAt(0) as CheckBox
            val label = row.getChildAt(1) as TextView
            label.text = (if (item.isDirectory) "📁 " else "📄 ") + item.name
            checkBox.setOnCheckedChangeListener(null)
            checkBox.isChecked = item in selected
            checkBox.setOnCheckedChangeListener { _, on ->
                if (on) selected.add(item) else selected.remove(item)
            }
            // 이름/빈 곳을 누르면: 폴더는 바로 들어가고, 파일은 선택이 토글된다
            val open = View.OnClickListener {
                if (item.isDirectory) {
                    dialogRef?.dismiss()
                    browseFolder(item)
                } else {
                    checkBox.isChecked = !checkBox.isChecked
                }
            }
            label.setOnClickListener(open)
            row.setOnClickListener(open)
            return row
        }
    }

    /** 이영훈닷컴ZIP 폴더의 압축 파일만 목록에 보여 준다. */
    private fun showZipsToSend() {
        withStoragePermission {
            worker.execute {
                val result = runCatching { ZipTools.listOutputZips(applicationContext) }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    result.onFailure { e ->
                        status.text = "목록을 불러올 수 없습니다: ${e.message ?: e.javaClass.simpleName}"
                    }.onSuccess { zips ->
                        if (zips.isEmpty()) {
                            status.text = "보낼 압축 파일이 없습니다. 먼저 압축해 주세요."
                        } else {
                            pickZipsToSend(zips)
                        }
                    }
                }
            }
        }
    }

    private fun pickZipsToSend(zips: List<ZipTools.OutputZip>) {
        val checked = BooleanArray(zips.size)
        AlertDialog.Builder(this)
            .setTitle("블루투스로 보낼 압축 파일")
            .setMultiChoiceItems(zips.map { it.name }.toTypedArray(), checked) { _, which, on ->
                checked[which] = on
            }
            .setPositiveButton("블루투스 보내기") { _, _ -> sendZips(zips, checked) }
            .setNeutralButton("웹서버로 공유") { _, _ -> shareOnWeb(zips, checked) }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 고른 압축 파일을 블루투스로 보낸다. */
    private fun sendZips(zips: List<ZipTools.OutputZip>, checked: BooleanArray) {
        val picked = zips.filterIndexed { i, _ -> checked[i] }.map { it.uri }
        if (picked.isEmpty()) {
            status.text = "고른 압축 파일이 없습니다"
            return
        }
        startActivity(ZipTools.bluetoothIntent(applicationContext, picked))
    }

    /** 고른 압축 파일을 웹서버로 공유하고, 공유 관리 창을 연다. */
    private fun shareOnWeb(zips: List<ZipTools.OutputZip>, checked: BooleanArray) {
        val picked = zips.filterIndexed { i, _ -> checked[i] }
        if (picked.isEmpty()) {
            status.text = "고른 압축 파일이 없습니다"
            return
        }
        ShareServer.add(applicationContext, picked)
        try {
            ShareServer.start()
        } catch (e: Exception) {
            status.text = "웹서버를 시작할 수 없습니다: ${e.message ?: e.javaClass.simpleName}"
            return
        }
        showShareManager()
    }

    /** 웹 공유 관리: 압축 파일 전체를 보여 주고, 체크한 것만 웹으로 공유한다. */
    private fun showShareManager() {
        worker.execute {
            val result = runCatching { ZipTools.listOutputZips(applicationContext) }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                result.onFailure { e ->
                    status.text = "목록을 불러올 수 없습니다: ${e.message ?: e.javaClass.simpleName}"
                }.onSuccess { zips ->
                    if (zips.isEmpty()) {
                        status.text = "이영훈닷컴ZIP 폴더에 압축 파일이 없습니다. 먼저 압축해 주세요."
                    } else {
                        openShareDialog(zips)
                    }
                }
            }
        }
    }

    private fun openShareDialog(zips: List<ZipTools.OutputZip>) {
        val nowShared = ShareServer.list().filter { it.enabled }.map { it.uri }.toSet()
        val checked = BooleanArray(zips.size) { zips[it].uri in nowShared }
        val ip = ShareServer.localIp()
        val url = if (ip != null) "http://$ip:${ShareServer.PORT}/" else "폰 IP를 찾을 수 없습니다 (Wi-Fi 연결 확인)"
        val serverState = if (ShareServer.isRunning) "서버 실행 중" else "서버 꺼짐"

        AlertDialog.Builder(this)
            .setTitle("웹 공유 ($serverState)\n$url")
            .setMultiChoiceItems(zips.map { it.name }.toTypedArray(), checked) { _, which, on ->
                checked[which] = on
            }
            .setPositiveButton("적용") { _, _ ->
                val enabled = zips.filterIndexed { i, _ -> checked[i] }.map { it.uri }.toSet()
                ShareServer.sync(applicationContext, zips, enabled)
                status.text = "공유 설정을 적용했습니다 (${enabled.size}개)\n$url"
            }
            .setNeutralButton(if (ShareServer.isRunning) "서버 끄기" else "서버 켜기") { _, _ ->
                if (ShareServer.isRunning) {
                    ShareServer.stop()
                    status.text = "웹 공유 서버를 껐습니다"
                } else {
                    try {
                        ShareServer.start()
                        status.text = "웹 공유 서버를 켰습니다\n$url"
                    } catch (e: Exception) {
                        status.text = "웹서버를 시작할 수 없습니다: ${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }
}
