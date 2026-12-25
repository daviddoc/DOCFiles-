package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Renombrado masivo: arriba se escribe la regla y debajo se ve cómo quedará cada nombre. */
class RenameActivity : Activity() {
    private lateinit var find: EditText
    private lateinit var replace: EditText
    private lateinit var regex: CheckBox
    private lateinit var removeAt: EditText
    private lateinit var removeCount: EditText
    private lateinit var insert: EditText
    private lateinit var insertAt: EditText
    private lateinit var fromEnd: CheckBox
    private lateinit var template: EditText
    private lateinit var start: EditText
    private lateinit var lower: CheckBox
    private lateinit var case: TextView
    private lateinit var apply: TextView
    private val sections = ArrayList<Triple<TextView, View, () -> Boolean>>()
    private var section = 0
    private var chosenCase = Rename.Case.SAME
    private var lines = emptyList<Rename.Line>()
    private val adapter = Lines()
    private fun dp(value: Int) = Ui.dp(this, value)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        // Si Android ha cerrado la app entre medias, la lista ya no existe.
        if (items.isEmpty()) return finish()

        fun field(label: String, text: String = "", number: Boolean = false) = EditText(this).apply {
            hint = label
            setText(text)
            isSingleLine = true
            textSize = 15f
            inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) = preview()
            })
        }
        fun check(label: String) = CheckBox(this).apply {
            text = label
            setOnCheckedChangeListener { _, _ -> preview() }
        }
        find = field("Buscar")
        replace = field("Cambiar por")
        regex = check("Expresión regular")
        removeAt = field("nº", number = true)
        removeCount = field("todas", number = true)
        insert = field("Texto")
        insertAt = field("nº", "1", number = true)
        fromEnd = check("Contar desde el final del nombre")
        template = field("Nombre nuevo", "{nombre}")
        start = field("Desde", "1", number = true)
        lower = check("Extensión en minúsculas")
        case = Ui.chip(this, "", 0) { chooseCase() }
        apply = Ui.chip(this, "", 0, Ui.ACCENT) { run() }

        fun row(vararg views: Pair<View, Float>) = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            for ((view, weight) in views) {
                addView(view, LinearLayout.LayoutParams(if (weight > 0) 0 else Ui.WRAP, Ui.WRAP, weight).apply { marginEnd = dp(6) })
            }
        }
        val tokens = LinearLayout(this)
        for ((label, token) in listOf(
            "Nombre" to "{nombre}", "Número" to "{n}", "Número 001" to "{n:03}", "Fecha de hoy" to "{fecha}",
            "Fecha del archivo" to "{modificado}", "Carpeta" to "{carpeta}",
        )) {
            tokens.addView(Ui.chip(this, label, 0) {
                val from = minOf(template.selectionStart, template.selectionEnd).coerceAtLeast(0)
                val to = maxOf(template.selectionStart, template.selectionEnd).coerceAtLeast(0)
                template.text.replace(from, to, token)
            })
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.SURFACE)
            setPadding(dp(14), dp(6), dp(10), dp(10))
            fun group(vararg rows: View) = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                rows.forEach(::addView)
            }
            fun label(text: String) = Ui.text(context, text, 15f, Ui.DIM)
            // Un apartado a la vista cada vez, para dejar sitio a la vista previa. Se aplican todos.
            val names = row()
            fun section(name: String, body: View, used: () -> Boolean) {
                val index = sections.size
                val chip = Ui.chip(context, name, 0) { section = index; preview() }
                chip.gravity = Gravity.CENTER
                sections += Triple(chip, body, used)
                names.addView(chip, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) })
            }
            section("Buscar", group(row(find to 1f, replace to 1f), row(regex to 1f))) { find.text.isNotEmpty() }
            section("Posición", group(
                row(label("Quitar desde la posición") to 0f, removeAt to 1f, label("cuántas") to 0f, removeCount to 1.4f),
                row(label("Insertar") to 0f, insert to 2.4f, label("en la posición") to 0f, insertAt to 1f),
                row(fromEnd to 1f),
            )) { removeAt.text.isNotEmpty() || insert.text.isNotEmpty() }
            section("Nombre", group(
                row(template to 3f, start to 1f),
                HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(tokens)
                },
                row(lower to 1f),
            )) { template.text.toString() != "{nombre}" || lower.isChecked }
            addView(names, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = dp(4); bottomMargin = dp(4) })
            sections.forEach { addView(it.second, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = dp(6) }) }
            for (chip in listOf(case, apply)) {
                chip.minHeight = dp(46)
                chip.gravity = Gravity.CENTER
            }
            addView(row(case to 1f, apply to 1f))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BACKGROUND)
            addView(form, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            addView(ListView(context).apply {
                divider = null
                adapter = this@RenameActivity.adapter
            }, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        })
        preview()
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun name(case: Rename.Case) = when (case) {
        Rename.Case.SAME -> "Mayúsculas: igual"
        Rename.Case.LOWER -> "todo en minúsculas"
        Rename.Case.UPPER -> "TODO EN MAYÚSCULAS"
        Rename.Case.SENTENCE -> "Como en una frase"
    }

    private fun chooseCase() {
        val options = Rename.Case.entries
        AlertDialog.Builder(this).setSingleChoiceItems(options.map(::name).toTypedArray(), chosenCase.ordinal) { dialog, which ->
            chosenCase = options[which]
            dialog.dismiss()
            preview()
        }.show()
    }

    private fun preview() {
        // Se llama también mientras se construyen los campos.
        if (!::apply.isInitialized) return
        val rule = Rename.Rule(
            find.text.toString(), replace.text.toString(), regex.isChecked,
            removeAt.text.toString().toIntOrNull()?.takeIf { it > 0 }, removeCount.text.toString().toIntOrNull(),
            insert.text.toString(), insertAt.text.toString().toIntOrNull() ?: 1, fromEnd.isChecked, template.text.toString(),
            start.text.toString().toIntOrNull() ?: 1, chosenCase, lower.isChecked,
        )
        lines = Rename.plan(items, rule, { taken[it].orEmpty() })
        val problems = lines.count { it.problem != null }
        val changes = lines.count { it.name != it.item.name }
        sections.forEachIndexed { i, (chip, body, used) ->
            body.visibility = if (i == section) View.VISIBLE else View.GONE
            chip.alpha = if (i == section) 1f else 0.6f
            // Un punto recuerda qué apartados están cambiando algo.
            chip.text = chip.text.toString().removeSuffix(" •") + if (used()) " •" else ""
            chip.background = Ui.ripple(if (i == section) Ui.SELECTED else Ui.CHIP, dp(10).toFloat())
        }
        case.text = name(chosenCase)
        apply.text = when {
            problems > 0 -> "$problems con problemas"
            changes == 0 -> "Sin cambios"
            else -> "Cambiar $changes"
        }
        apply.isEnabled = problems == 0 && changes > 0
        apply.alpha = if (apply.isEnabled) 1f else 0.45f
        adapter.notifyDataSetChanged()
    }

    private fun run() {
        Browser.renameMany(this, lines)
        finish()
    }

    private inner class Lines : BaseAdapter() {
        override fun getCount() = lines.size
        override fun getItem(position: Int) = lines[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView as? LinearLayout ?: LinearLayout(this@RenameActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(9), dp(16), dp(9))
                addView(Ui.text(context, "", 13f, Ui.DIM))
                addView(Ui.text(context, "", 15f).apply { typeface = resources.getFont(R.font.dejavu_sans_mono) })
            }
            val line = lines[position]
            (view.getChildAt(0) as TextView).text = line.item.name + (line.problem?.let { "   ·   $it" } ?: "")
            (view.getChildAt(1) as TextView).apply {
                text = line.name
                setTextColor(if (line.problem != null) Ui.WARN else if (line.name == line.item.name) Ui.DIM else Ui.TEXT)
            }
            view.setBackgroundColor(if (position % 2 == 1) Ui.ODD else Ui.BACKGROUND)
            return view
        }
    }

    companion object {
        var items = emptyList<RemoteItem>()
        var taken = emptyMap<String, Set<String>>()
    }
}
