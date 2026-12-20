package kr.barkle.attendance

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.Settings
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDate
import kotlin.math.abs

class MainActivity : Activity() {

    companion object {
        private const val REQ_CONTACT = 41
    }

    private var date: LocalDate = LocalDate.now()
    private lateinit var scroll: ScrollView
    private lateinit var root: LinearLayout
    private val db by lazy { Db.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString("date")?.let { date = LocalDate.parse(it) }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(32))
        }
        scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        Notifier.ensureChannels(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (!Alarms.canExact(this) && Build.VERSION.SDK_INT >= 31) {
            AlertDialog.Builder(this)
                .setTitle("정확한 알림 시각 허용")
                .setMessage("정해진 시각에 알림이 울리려면 '알람 및 리마인더' 권한을 허용해 주세요.")
                .setPositiveButton("설정 열기") { _, _ ->
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))
                    )
                }
                .setNegativeButton("나중에", null)
                .show()
        }
        Alarms.scheduleAll(this)
        Updater.check(this, manual = false)
    }

    // ---------- 좌우 스와이프로 날짜 이동 ----------
    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                swiping = false
            }
            MotionEvent.ACTION_MOVE -> if (!swiping) {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (abs(dx) > dp(40) && abs(dx) > abs(dy) * 2) {
                    // 가로로 크게 밀면 버튼 누름·스크롤을 취소하고 스와이프로 처리
                    swiping = true
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            MotionEvent.ACTION_UP -> if (swiping) {
                swiping = false
                val dx = ev.rawX - downX
                if (abs(dx) > dp(80)) {
                    date = if (dx < 0) date.plusDays(1) else date.minusDays(1)
                    render()
                    scroll.post { scroll.scrollTo(0, 0) }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> swiping = false
        }
        if (swiping) return true
        return super.dispatchTouchEvent(ev)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("date", date.toString())
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun refresh() = root.post { render() }

    private fun render() {
        val sy = scroll.scrollY
        root.removeAllViews()
        val ds = date.toString()

        // 날짜 이동
        val dateBtn = btn(Att.pretty(date)) { pickDate() }.apply { textSize = 17f }
        root.addView(
            hrow(
                btn("◀") { date = date.minusDays(1); render() },
                weighted(dateBtn),
                btn("▶") { date = date.plusDays(1); render() },
            )
        )
        root.addView(
            hrow(
                weighted(btn("오늘") { date = LocalDate.now(); render() }),
                weighted(btn("통계") { startActivity(Intent(this, StatsActivity::class.java)) }),
                weighted(btn("설정") { startActivity(Intent(this, SettingsActivity::class.java)) }),
            )
        )
        if (!SchoolCalendar.isSchoolDay(this, date)) {
            root.addView(label("※ 등교일이 아닌 날입니다 (주말·휴일)", 13f, color = "#B00020"))
        }

        val students = db.students()
        if (students.isEmpty()) {
            root.addView(section("학급 명단이 없습니다"))
            root.addView(label("설정에서 학급 명단을 먼저 입력하세요."))
            return
        }

        val daily = db.daily(ds)
        val recs = db.records(ds)
        val recBySid = recs.groupBy { it.studentId }
        val smap = db.studentMap()

        // ---------- 조회 ----------
        root.addView(section("조회 — 없는 학생을 누르세요"))
        root.addView(
            label(
                "한 번 누르면 빨강(아직 안 옴). 다시 누르면 '조회지각 표시'(등교 확인) 또는 '조회지각 삭제'. 조회지각 카드를 누르면 벌점 부여. " +
                    "길게 누르면 결석·지각·조퇴·결과 입력.",
                12f, color = "#666666"
            )
        )

        val grid = GridLayout(this).apply { columnCount = 5 }
        for (s in students) {
            val d = daily[s.id]
            val r = recBySid[s.id].orEmpty()
            val absent = r.any { it.category == "결석" }
            // 조회 때 없었다가 등교 확인된 학생 → 색은 원래대로, 카드 맨 아래에 '조회지각'
            val homeroomLate = d != null && d.missing && d.arrived && !absent
            val (bg, fg) = when {
                absent -> "#6A4C93" to "#FFFFFF"
                d != null && d.missing && !d.arrived -> "#D64545" to "#FFFFFF"
                r.isNotEmpty() -> "#E89B2C" to "#FFFFFF"
                else -> "#EEEEEE" to "#222222"
            }
            // 카드: 위에 번호·이름 한 줄(작게), 아래에 출결 줄임말 (예: 질병조 3-6)
            val b = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                // 모든 카드에 테두리 (표시 없는 학생도 칸이 구분되도록)
                background = rounded(Color.parseColor(bg), dp(10).toFloat(), dp(1), Color.parseColor("#9E9E9E"))
                setPadding(dp(2), dp(5), dp(2), dp(3))
                isClickable = true
                isLongClickable = true
                addView(TextView(this@MainActivity).apply {
                    text = "${s.num} ${s.name}"
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor(fg))
                })
                if (r.isNotEmpty()) {
                    addView(TextView(this@MainActivity).apply {
                        text = r.joinToString("\n") { Att.shortLabel(it) }
                        textSize = 13f
                        gravity = Gravity.CENTER
                        setTextColor(Color.parseColor(fg))
                        setPadding(0, dp(5), 0, 0)
                    })
                }
                if (homeroomLate) {
                    addView(View(this@MainActivity), LinearLayout.LayoutParams(MATCH, 0, 1f))
                    addView(TextView(this@MainActivity).apply {
                        text = "조회지각"
                        textSize = 11f
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        setTextColor(Color.parseColor(if (fg == "#FFFFFF") "#FFFFFF" else "#D64545"))
                    })
                }
                setOnClickListener {
                    when {
                        d == null || !d.missing -> {
                            db.setMissing(ds, s.id, true)
                            render()
                        }
                        !d.arrived -> choiceDialog(
                            "${s.num}번 ${s.name}", null,
                            // 등교 확인: 색은 원래대로, 조회지각 표시는 남김
                            "조회지각 표시" to { db.setArrived(ds, s.id, true); render() },
                            "조회지각 삭제" to { db.setMissing(ds, s.id, false); render() },
                            "닫기" to {},
                        )
                        else -> homeroomLateDialog(s, ds)
                    }
                }
                setOnLongClickListener {
                    openRecord(s, ds, d?.missing == true)
                    true
                }
            }
            val p = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                height = maxOf(dp(64), dp(40) + dp(18) * r.size)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(b, p)
        }
        root.addView(grid)
        root.addView(
            label("빨강: 아직 안 옴 · 보라: 결석 · 주황: 그 외 출결 기록 · 아래 '조회지각': 조회 뒤 등교", 12f, color = "#666666")
        )

        // ---------- 조회 때 없던 학생 ----------
        val missing = students.filter { daily[it.id]?.missing == true }
        if (missing.isNotEmpty()) {
            val unresolved = db.unresolved(ds)
            root.addView(section("조회지각 (미확인 ${unresolved.size}명)"))
            for (s in missing) {
                val d = daily.getValue(s.id)
                val absentRecs = recBySid[s.id].orEmpty().filter { it.category == "결석" }
                val cb = CheckBox(this).apply {
                    text = "${s.num}번 ${s.name}  출석"
                    textSize = 17f
                    isChecked = d.arrived
                    isEnabled = absentRecs.isEmpty()
                    setOnCheckedChangeListener { _, checked ->
                        db.setArrived(ds, s.id, checked)
                        refresh()
                    }
                }
                val info = label(absentRecs.joinToString(", ") { it.label }, 14f, color = "#6A4C93")
                root.addView(hrow(weighted(cb), info, btn("사유") { openRecord(s, ds, true) }))
            }
            val times = Prefs.checkTimes(this).joinToString(", ") { Att.fmtTime(it) }
            root.addView(
                label(
                    if (unresolved.isEmpty()) "모두 확인됨 — 남은 출석 확인 알림은 울리지 않습니다."
                    else "미확인 학생이 남아 있으면 $times 에 알림이 옵니다.",
                    13f, color = "#666666"
                )
            )
        }

        // ---------- 이날 출결 기록 ----------
        root.addView(section("이날 출결 기록"))
        if (recs.isEmpty()) {
            root.addView(label("없음", 14f, color = "#666666"))
        } else {
            for (r in recs.sortedWith(compareBy<Record>({ smap[it.studentId]?.num ?: 0 }, { it.id }))) {
                val s = smap[r.studentId]
                val memo = if (r.memo.isNotBlank()) "  ${r.memo}" else ""
                val per = if (r.periods.isNotBlank() && r.category != "결석") "\n${r.periods}" else ""
                val trip = db.groupRange(r.grp)?.takeIf { it.first != it.second }
                    ?.let { "  (${Att.short(it.first)}~${Att.short(it.second)})" } ?: ""
                val docs = if (r.needsDoc) "\n서류: " + Att.docsOf(r).joinToString(", ") else ""
                val t = label("${s?.num ?: "?"}번 ${s?.name ?: "?"}  ${r.label}$memo$trip$per$docs", 16f)
                val row = hrow(weighted(t)).apply { setPadding(0, dp(6), 0, dp(6)) }
                if (r.needsDoc && s != null) {
                    row.addView(btn("증빙서류") { docsDialog(r, s) })
                }
                val del = {
                    val range = db.groupRange(r.grp)
                    val b = AlertDialog.Builder(this)
                        .setMessage("${s?.name ?: ""} ${r.label} 기록을 삭제할까요?")
                        .setPositiveButton(if (range != null) "이 날만 삭제" else "삭제") { _, _ -> db.deleteRecord(r.id); render() }
                        .setNegativeButton("취소", null)
                    if (range != null && range.first != range.second) {
                        b.setNeutralButton("기간 전체 삭제 (${Att.short(range.first)}~${Att.short(range.second)})") { _, _ ->
                            db.deleteGroup(r.grp); render()
                        }
                    }
                    b.show()
                    true
                }
                row.setOnLongClickListener { del() }
                t.setOnLongClickListener { del() }
                root.addView(row)
            }
            root.addView(label("기록을 길게 누르면 삭제합니다", 12f, color = "#666666"))
        }

        scroll.post { scroll.scrollTo(0, sy) }
    }

    private fun pickDate() {
        DatePickerDialog(
            this,
            { _, y, m, d -> date = LocalDate.of(y, m + 1, d); render() },
            date.year, date.monthValue - 1, date.dayOfMonth
        ).show()
    }

    /** 네모 버튼 모양 선택지 (라디오 동그라미 없이, 고르면 초록) */
    private fun squareChoice(text: String, viewId: Int) = RadioButton(this).apply {
        this.text = text
        id = viewId
        textSize = 16f
        gravity = Gravity.CENTER
        buttonDrawable = null
        setPadding(0, dp(10), 0, dp(10))
        background = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_checked),
                rounded(Color.parseColor("#2E7D5B"), dp(6).toFloat(), dp(1), Color.parseColor("#9E9E9E"))
            )
            addState(
                intArrayOf(),
                rounded(Color.parseColor("#F2F2F2"), dp(6).toFloat(), dp(1), Color.parseColor("#9E9E9E"))
            )
        }
        setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.WHITE, Color.parseColor("#222222"))
            )
        )
    }

    private fun squareParams() = RadioGroup.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }

    /** 위아래로 큰 버튼이 놓인 선택 창 */
    private fun choiceDialog(title: String, message: String?, vararg options: Pair<String, () -> Unit>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        if (message != null) box.addView(label(message, 17f).apply { setPadding(0, 0, 0, dp(12)) })
        val dlg = AlertDialog.Builder(this).setTitle(title).setView(box).create()
        for ((text, action) in options) {
            box.addView(btn(text) {
                dlg.dismiss()
                action()
            }.apply { textSize = 16f }, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        dlg.show()
    }

    /** 조회지각 표시된 카드: 학년도 누적 횟수 안내 + 지우기 / 그대로 두기 / 벌점 부여 */
    private fun homeroomLateDialog(s: Student, ds: String) {
        val day = LocalDate.parse(ds)
        val count = db.homeroomLates(Att.schoolYearStart(day).toString(), ds).count { it.second == s.id }
        choiceDialog(
            "${s.num}번 ${s.name}", "조회지각 횟수 ${count}번입니다.",
            "조회지각 지우기" to { db.setMissing(ds, s.id, false); render() },
            "그대로 두기" to {},
            "벌점 부여" to { openEalimi() },
        )
    }

    /** e알리미 상벌점 부여 화면을 바로 연다 (설정에서 주소 변경 가능) */
    private fun openEalimi() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Prefs.ealimiUrl(this))))
        } catch (e: Exception) {
            Toast.makeText(this, "주소를 열 수 없습니다", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- 증빙서류 · 학부모 문자 ----------

    /** 증빙서류 입력 팝업: 출결신고서는 자동, 자주 쓰는 서류는 체크, 그 외는 직접 입력(쉼표 구분) */
    private fun docsDialog(r: Record, s: Student) {
        val required = Att.requiredDocOf(r)
        val presets = Prefs.docPresets(this).filter { it != required && it != Att.REQUIRED_DOC }
        val current = Prefs.splitDocs(r.docs).filter { it != required && it != Att.REQUIRED_DOC }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(CheckBox(this).apply {
            text = "$required (자동)"
            textSize = 16f
            isChecked = true
            isEnabled = false
        })
        val checks = presets.map { d ->
            CheckBox(this).apply {
                text = d
                textSize = 16f
                isChecked = d in current
            }
        }
        checks.forEach { box.addView(it) }
        val extra = EditText(this).apply {
            hint = "그 외 서류 (여러 개는 , 로 구분)"
            setText(current.filter { it !in presets }.joinToString(", "))
        }
        box.addView(extra)

        val contact = db.parentContact(s.id)
        box.addView(
            label(
                "학부모 연락처: " + (contact?.let { "${it.first} (${it.second})" } ?: "없음 — 문자 보낼 때 고릅니다"),
                13f, color = "#666666"
            ).apply { setPadding(0, dp(10), 0, 0) }
        )
        if (contact != null) {
            box.addView(btn("연락처 바꾸기") { pickContact(s.id, null) })
        }

        fun collect(): String =
            (checks.filter { it.isChecked }.map { it.text.toString() } + Prefs.splitDocs(extra.text.toString()))
                .distinct().joinToString(", ")

        AlertDialog.Builder(this)
            .setTitle("${s.num}번 ${s.name} ${r.label} 증빙서류")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장") { _, _ -> db.setDocs(r.id, collect()); render() }
            .setNeutralButton("저장 후 학부모 문자") { _, _ ->
                db.setDocs(r.id, collect())
                render()
                val saved = db.records(r.date).firstOrNull { it.id == r.id } ?: r
                sendParentSms(saved, s)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun smsMessage(r: Record, s: Student): String {
        fun kdate(d: String): String {
            val x = LocalDate.parse(d)
            return "${x.monthValue}월 ${x.dayOfMonth}일(${x.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.KOREAN)})"
        }
        val range = db.groupRange(r.grp)
        val date = if (range != null && range.first != range.second) "${kdate(range.first)}~${kdate(range.second)}" else kdate(r.date)
        val periods = if (r.category != "결석" && r.periods.isNotBlank()) r.periods else ""
        // 체험학습결과보고서: 주말 포함 달력 기준 일수 / 그 외: 등교일 기준 일수 (주말·휴일 제외)
        val trip = Att.requiredDocOf(r) == Att.TRIP_DOC
        val days = if (trip) Prefs.tripDeadline(this).toIntOrNull() ?: 7
        else Prefs.docDeadline(this).toIntOrNull() ?: 3
        val due = if (trip) LocalDate.now().plusDays(days.toLong())
        else SchoolCalendar.addSchoolDays(this, LocalDate.now(), days)
        return Prefs.smsTemplate(this)
            .replace("{학교}", Prefs.schoolName(this))
            .replace("{학년}", Prefs.grade(this))
            .replace("{반}", Prefs.classNo(this))
            .replace("{담임}", Prefs.teacherName(this))
            .replace("{학생}", s.name)
            .replace("{날짜}", date)
            .replace("{출결}", r.label)
            .replace("{교시}", periods)
            .replace("{사유}", r.memo)
            .replace("{서류}", Att.docsOf(r).joinToString(", "))
            .replace("{기한일수}", days.toString())
            .replace("{기한}", kdate(due.toString()))
    }

    /** 문자 앱을 번호·내용이 채워진 상태로 연다 (전송은 선생님이 직접). 연락처가 없으면 먼저 고른다. */
    private fun sendParentSms(r: Record, s: Student) {
        val contact = db.parentContact(s.id)
        if (contact == null) {
            Toast.makeText(this, "${s.name} 학생의 학부모 연락처를 고르세요", Toast.LENGTH_SHORT).show()
            pickContact(s.id, r.id)
            return
        }
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(contact.second)))
            .putExtra("sms_body", smsMessage(r, s))
        try {
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "문자 앱을 열 수 없습니다", Toast.LENGTH_LONG).show()
        }
    }

    // 연락처 고르기: 권한 없이 사용자가 고른 연락처 한 개만 받음
    private var pickSid: Long = -1
    private var pickThenSmsRecord: Long = -1

    private fun pickContact(sid: Long, thenSmsRecordId: Long?) {
        pickSid = sid
        pickThenSmsRecord = thenSmsRecordId ?: -1
        try {
            startActivityForResult(
                Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI), REQ_CONTACT
            )
        } catch (e: Exception) {
            Toast.makeText(this, "연락처 앱을 열 수 없습니다", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CONTACT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val cols = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val picked = try {
            contentResolver.query(uri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) (c.getString(0) ?: "") to (c.getString(1) ?: "") else null
            }
        } catch (e: Exception) {
            null
        }
        if (picked == null || picked.second.isBlank() || pickSid < 0) {
            Toast.makeText(this, "연락처 번호를 읽지 못했습니다", Toast.LENGTH_LONG).show()
            return
        }
        db.setParentContact(pickSid, picked.first, picked.second)
        Toast.makeText(this, "학부모 연락처 저장: ${picked.first}", Toast.LENGTH_SHORT).show()
        val sid = pickSid
        val recId = pickThenSmsRecord
        pickSid = -1
        pickThenSmsRecord = -1
        if (recId >= 0) {
            val st = db.studentMap()[sid] ?: return
            val rec = db.recordById(recId) ?: return
            sendParentSms(rec, st)
        }
    }

    /** 길게 누르기/사유: 기록이 없으면 새로 입력, 1건이면 수정, 여러 건이면 고르기 */
    private fun openRecord(s: Student, ds: String, wasMissing: Boolean) {
        val existing = db.records(ds).filter { it.studentId == s.id }
        when (existing.size) {
            0 -> recordDialog(s, ds, wasMissing, null)
            1 -> recordDialog(s, ds, wasMissing, existing[0])
            else -> {
                val items = existing.map { r ->
                    "수정: ${r.label}" + if (r.periods.isNotBlank() && r.category != "결석") " (${r.periods})" else ""
                } + "새 기록 추가"
                AlertDialog.Builder(this)
                    .setTitle("${s.num}번 ${s.name}")
                    .setItems(items.toTypedArray()) { _, which ->
                        recordDialog(s, ds, wasMissing, existing.getOrNull(which))
                    }
                    .setNegativeButton("닫기", null)
                    .show()
            }
        }
    }

    private fun recordDialog(s: Student, ds: String, wasMissing: Boolean, edit: Record?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        // 종류(인정·질병…)를 위, 출결(결석·지각…)을 아래에: "질병결석"처럼 부르는 순서
        box.addView(label("종류", 14f, true))
        val reasonGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        Att.REASONS.forEachIndexed { i, r ->
            reasonGroup.addView(squareChoice(r, 200 + i), squareParams())
        }
        box.addView(reasonGroup)
        if (edit != null) {
            val ri = Att.REASONS.indexOf(edit.reason)
            if (ri >= 0) reasonGroup.check(200 + ri)
        }

        box.addView(label("출결", 14f, true).apply { setPadding(0, dp(10), 0, 0) })
        val catGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        Att.CATEGORIES.forEachIndexed { i, c ->
            catGroup.addView(squareChoice(c, 100 + i), squareParams())
        }
        catGroup.check(
            if (edit != null) 100 + Att.CATEGORIES.indexOf(edit.category).coerceAtLeast(0)
            else if (wasMissing) 100 else 102
        )
        box.addView(catGroup)

        // ---------- 교시 ----------
        var n = Prefs.periodsOn(this, LocalDate.parse(ds))
        // 수정일 때 저장된 결시교시에서 처음 선택값을 되살림
        val saved = edit?.let { Att.parsePeriods(it.periods) }.orEmpty()
        val savedNums = saved.filter { it in 1 until Att.END }
        if (edit != null && (edit.category == "결석" || edit.category == "조퇴") && savedNums.isNotEmpty()) {
            n = savedNums.max()
        }
        if (savedNums.isNotEmpty()) n = maxOf(n, savedNums.max())
        var presetFrom: Int? = saved.firstOrNull()
        var presetTo: Int? = saved.lastOrNull()?.let { if (edit?.category == "결과" && it == saved.first()) -1 else it }
        // 교시 선택 상태 (숫자 버튼 줄로 고름)
        var selFrom = 0
        var selTo = 0
        var pickingEnd = false
        var lastCat: String? = null
        var refresh: () -> Unit = {}

        fun spinner(opts: List<Int>, sel: Int, name: (Int) -> String) = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, opts.map(name)
            )
            setSelection(opts.indexOf(sel).coerceAtLeast(0))
        }

        /** 조 1 2 3 … 종 버튼 한 줄. 선택된 교시는 초록 */
        fun periodRow(opts: List<Int>, isOn: (Int) -> Boolean, onTap: (Int) -> Unit) =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
                for (p in opts) {
                    val on = isOn(p)
                    addView(TextView(this@MainActivity).apply {
                        text = when (p) { Att.HOMEROOM -> "조"; Att.END -> "종"; else -> "$p" }
                        textSize = 15f
                        gravity = Gravity.CENTER
                        setTextColor(Color.parseColor(if (on) "#FFFFFF" else "#222222"))
                        background = rounded(
                            Color.parseColor(if (on) "#2E7D5B" else "#F2F2F2"), dp(6).toFloat(),
                            dp(1), Color.parseColor("#9E9E9E")
                        )
                        setPadding(0, dp(9), 0, dp(9))
                        setOnClickListener { onTap(p); refresh() }
                    }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
                }
            }

        box.addView(label("교시", 14f, true).apply { setPadding(0, dp(10), 0, 0) })
        val nOpts = (4..9).toList()
        val nSp = spinner(nOpts, n) { "이날 ${it}교시까지 수업" }
        box.addView(nSp)
        val periodBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(periodBox)

        fun rebuild() {
            periodBox.removeAllViews()
            val cat = Att.CATEGORIES.getOrNull(catGroup.checkedRadioButtonId - 100)
            if (cat != lastCat) {
                // 출결 구분이 바뀌면 처음 선택값(수정 중이면 저장된 값)으로
                when (cat) {
                    "지각" -> selTo = presetTo ?: 1
                    "조퇴" -> selFrom = presetFrom ?: minOf(5, n)
                    "결과" -> {
                        selFrom = presetFrom ?: 1
                        selTo = presetTo?.takeIf { it >= 0 } ?: selFrom
                    }
                }
                pickingEnd = false
                lastCat = cat
            }
            // 교시 수가 줄었을 때 범위 안으로
            selFrom = if (selFrom == Att.END) selFrom else selFrom.coerceIn(0, n)
            selTo = selTo.coerceIn(0, n)
            when (cat) {
                "지각" -> {
                    periodBox.addView(label("몇 교시까지 빠졌나", 14f))
                    periodBox.addView(periodRow(listOf(Att.HOMEROOM) + (1..n).toList(), { it <= selTo }) { selTo = it })
                }
                "조퇴" -> {
                    periodBox.addView(label("몇 교시부터 조퇴", 14f))
                    periodBox.addView(
                        periodRow((1..n).toList() + Att.END, { it == Att.END || (selFrom != Att.END && it >= selFrom) }) { selFrom = it }
                    )
                }
                "결과" -> {
                    periodBox.addView(label("시작 교시를 누르고, 여러 시간이면 끝 교시를 한 번 더", 14f))
                    periodBox.addView(periodRow((1..n).toList(), { it in selFrom..selTo }) { p ->
                        if (pickingEnd && p >= selFrom) {
                            selTo = p
                            pickingEnd = false
                        } else {
                            selFrom = p
                            selTo = p
                            pickingEnd = true
                        }
                    })
                }
            }
            if (cat != null) {
                periodBox.addView(
                    label("결시교시: " + Att.periodsText(cat, n, selFrom, selTo), 13f, color = "#666666")
                )
            }
        }
        refresh = { rebuild() }
        rebuild()
        presetFrom = null
        presetTo = null
        catGroup.setOnCheckedChangeListener { _, _ -> rebuild() }
        nSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val v = nOpts[position]
                if (v != n) {
                    n = v
                    rebuild()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val memo = EditText(this).apply {
            hint = "사유 (예: 감기, 진학설명회 참석)"
            isSingleLine = true
            gravity = Gravity.START
            if (edit != null) setText(edit.memo)
        }
        box.addView(memo)

        // ---------- 인정 사유 빠른 선택 (체험학습, 생리통) ----------
        val quickBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(quickBox)
        val quick = Att.QUICK_REASONS.map { q ->
            CheckBox(this).apply {
                text = q
                textSize = 16f
                isChecked = edit?.memo?.startsWith(q) == true
            }
        }
        quickBox.addView(hrow(label("빠른 선택  ", 14f, true), *quick.toTypedArray()))

        // 체험학습 기간 (새로 입력하는 결석일 때만)
        val editRange = edit?.let { db.groupRange(it.grp) }
        var rangeStart = editRange?.let { LocalDate.parse(it.first) } ?: LocalDate.parse(ds)
        var rangeEnd = editRange?.let { LocalDate.parse(it.second) } ?: rangeStart
        val rangeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(rangeBox)
        val startBtn = btn("") {}
        val endBtn = btn("") {}
        fun showRange() {
            startBtn.text = Att.short(rangeStart.toString())
            endBtn.text = Att.short(rangeEnd.toString())
        }
        startBtn.setOnClickListener {
            DatePickerDialog(this, { _, y, m, d ->
                rangeStart = LocalDate.of(y, m + 1, d)
                if (rangeEnd.isBefore(rangeStart)) rangeEnd = rangeStart
                showRange()
            }, rangeStart.year, rangeStart.monthValue - 1, rangeStart.dayOfMonth).show()
        }
        endBtn.setOnClickListener {
            DatePickerDialog(this, { _, y, m, d ->
                rangeEnd = LocalDate.of(y, m + 1, d)
                if (rangeEnd.isBefore(rangeStart)) rangeStart = rangeEnd
                showRange()
            }, rangeEnd.year, rangeEnd.monthValue - 1, rangeEnd.dayOfMonth).show()
        }
        showRange()
        rangeBox.addView(hrow(label("체험학습 기간  ", 14f, true), weighted(startBtn), label(" ~ "), weighted(endBtn)))
        rangeBox.addView(label("기간 안의 등교일마다 결석이 자동으로 입력됩니다 (주말·휴일 제외)", 12f, color = "#666666"))

        fun isTripRange() =
            catGroup.checkedRadioButtonId == 100 + Att.CATEGORIES.indexOf("결석") &&
            reasonGroup.checkedRadioButtonId == 200 + Att.REASONS.indexOf("인정") &&
            quick.firstOrNull()?.isChecked == true

        fun updateExtras() {
            val inj = reasonGroup.checkedRadioButtonId == 200 + Att.REASONS.indexOf("인정")
            quickBox.visibility = if (inj) View.VISIBLE else View.GONE
            rangeBox.visibility = if (isTripRange()) View.VISIBLE else View.GONE
        }
        quick.forEachIndexed { i, cb ->
            cb.setOnCheckedChangeListener { _, checked ->
                val q = Att.QUICK_REASONS[i]
                if (checked) {
                    quick.forEachIndexed { j, other -> if (j != i && other.isChecked) other.isChecked = false }
                    memo.setText(q)
                    memo.setSelection(memo.text.length)
                } else if (memo.text.toString().startsWith(q)) {
                    memo.setText("")
                }
                updateExtras()
            }
        }
        reasonGroup.setOnCheckedChangeListener { _, _ -> updateExtras() }
        catGroup.setOnCheckedChangeListener { _, _ -> rebuild(); updateExtras() }
        updateExtras()

        val builder = AlertDialog.Builder(this)
            .setTitle("${s.num}번 ${s.name} 출결 ${if (edit != null) "수정" else "입력"}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
        if (edit != null) {
            builder.setNeutralButton("새 기록 추가") { _, _ -> recordDialog(s, ds, wasMissing, null) }
        }
        val dlg = builder.create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ci = catGroup.checkedRadioButtonId - 100
                val ri = reasonGroup.checkedRadioButtonId - 200
                if (ci !in Att.CATEGORIES.indices || ri !in Att.REASONS.indices) {
                    Toast.makeText(this, "출결과 종류를 선택하세요", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val cat = Att.CATEGORIES[ci]
                var from = 0
                var to = 0
                when (cat) {
                    "지각" -> to = selTo
                    "조퇴" -> from = selFrom
                    "결과" -> {
                        from = selFrom
                        to = maxOf(selFrom, selTo)
                    }
                }
                val periodsText = Att.periodsText(cat, n, from, to)
                if (isTripRange() && rangeEnd.isAfter(rangeStart)) {
                    // 체험학습 기간: 등교일마다 출석인정결석 입력, 서류 안내는 마지막 날 다음 등교일에 한 번
                    val days = generateSequence(rangeStart) { it.plusDays(1) }
                        .takeWhile { !it.isAfter(rangeEnd) }
                        .filter { SchoolCalendar.isSchoolDay(this, it) }
                        .toList()
                    if (days.isEmpty()) {
                        Toast.makeText(this, "기간 안에 등교일이 없습니다", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    // 수정 중인 기록(또는 그 기간 묶음)은 지우고 기간 전체로 다시 입력
                    if (edit != null) {
                        if (edit.grp.isNotEmpty()) db.deleteGroup(edit.grp) else db.deleteRecord(edit.id)
                    }
                    val grp = "trip-${System.currentTimeMillis()}"
                    val memoText = memo.text.toString().trim()
                    var added = 0
                    for ((i, day) in days.withIndex()) {
                        val dayStr = day.toString()
                        if (db.records(dayStr).any { it.studentId == s.id && it.category == "결석" }) continue
                        db.addRecord(
                            dayStr, s.id, "결석", "인정", memoText,
                            Att.periodsText("결석", Prefs.periodsOn(this, day), 0, 0),
                            grp, alerted = i < days.size - 1
                        )
                        added++
                    }
                    Toast.makeText(this, "${days.first().monthValue}/${days.first().dayOfMonth}~${days.last().monthValue}/${days.last().dayOfMonth} 등교일 ${added}일 입력", Toast.LENGTH_SHORT).show()
                } else if (edit != null) {
                    db.updateRecord(edit.id, ds, s.id, cat, Att.REASONS[ri], memo.text.toString().trim(), periodsText)
                } else {
                    db.addRecord(ds, s.id, cat, Att.REASONS[ri], memo.text.toString().trim(), periodsText)
                }
                dlg.dismiss()
                render()
            }
        }
        dlg.show()
    }
}
