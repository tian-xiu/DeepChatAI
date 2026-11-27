package com.kristian.deepchatai

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 长期记忆管理：列表查看、单条删除、清空全部。 */
class MemoryActivity : AppCompatActivity() {

    private lateinit var db: ChatDbHelper
    private lateinit var adapter: MemoryAdapter
    private lateinit var emptyText: TextView
    private lateinit var countText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_memory)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "长期记忆"

        db = ChatDbHelper(this)
        emptyText = findViewById(R.id.memoryEmptyText)
        countText = findViewById(R.id.memoryCountText)

        val list = findViewById<RecyclerView>(R.id.memoryRecyclerView)
        list.layoutManager = LinearLayoutManager(this)
        adapter = MemoryAdapter(
            onDelete = { item ->
                AlertDialog.Builder(this)
                    .setTitle("删除这条记忆")
                    .setMessage(item.text)
                    .setPositiveButton("删除") { _, _ ->
                        db.deleteMemoryItem(item.id)
                        refreshList()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        )
        list.adapter = adapter

        findViewById<TextView>(R.id.memoryClearButton).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空全部记忆")
                .setMessage("将删除全部长期记忆条目，此操作不可恢复。确定吗？")
                .setPositiveButton("清空") { _, _ ->
                    db.clearMemoryItems()
                    refreshList()
                    Toast.makeText(this, "已清空长期记忆", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        refreshList()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun refreshList() {
        val items = db.listMemoryItems()
        adapter.items = items
        countText.text = "共 ${items.size} 条（上限 ${MemoryStore.MAX_ITEMS} 条）"
        emptyText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private class MemoryAdapter(
        private val onDelete: (MemoryItem) -> Unit
    ) : RecyclerView.Adapter<MemoryAdapter.Holder>() {

        var items: List<MemoryItem> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val kind: TextView = view.findViewById(R.id.memoryKind)
            val text: TextView = view.findViewById(R.id.memoryText)
            val meta: TextView = view.findViewById(R.id.memoryMeta)
            val delete: TextView = view.findViewById(R.id.memoryDelete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_memory, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.kind.text = MemoryStore.kindLabel(item.kind)
            holder.text.text = item.text
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(item.updatedAt))
            holder.meta.text = "命中 ${item.hits} 次 · $time"
            holder.delete.setOnClickListener { onDelete(item) }
        }

        override fun getItemCount(): Int = items.size
    }
}
