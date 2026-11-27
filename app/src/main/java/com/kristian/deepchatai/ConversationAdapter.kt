package com.kristian.deepchatai

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

interface ConversationActions {
    fun onOpen(conv: Conversation)
    fun onRename(conv: Conversation)
    fun onTogglePin(conv: Conversation)
    fun onDelete(conv: Conversation)
}

/** 侧边栏对话列表：标题 + 摘要 + 时间，置顶在前，长按进入多选。 */
class ConversationAdapter(
    private val actions: ConversationActions
) : RecyclerView.Adapter<ConversationAdapter.ViewHolder>() {

    var items: List<Conversation> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    /** 会话 id → 摘要（最后一条消息前 30 字）。 */
    var snippets: Map<Long, String> = emptyMap()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    /** 多选状态变化时通知 Activity 刷新选择栏。 */
    var onSelectionChanged: (() -> Unit)? = null

    var selectionMode: Boolean = false
        set(value) {
            field = value
            if (!value) selectedIds.clear()
            notifyDataSetChanged()
            onSelectionChanged?.invoke()
        }

    val selectedIds = mutableSetOf<Long>()

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val check: CheckBox = view.findViewById(R.id.convCheck)
        val pin: TextView = view.findViewById(R.id.convPin)
        val title: TextView = view.findViewById(R.id.convTitle)
        val snippet: TextView = view.findViewById(R.id.convSnippet)
        val time: TextView = view.findViewById(R.id.convTime)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_conversation, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val conv = items[position]
        holder.title.text = conv.title
        holder.snippet.text = snippets[conv.id].orEmpty()
        holder.time.text = formatTime(conv.updatedAt)
        holder.pin.visibility = if (conv.pinned) View.VISIBLE else View.GONE
        holder.check.visibility = if (selectionMode) View.VISIBLE else View.GONE
        holder.check.isChecked = selectedIds.contains(conv.id)
        holder.itemView.setBackgroundResource(
            if (selectedIds.contains(conv.id)) R.color.item_selected_bg
            else android.R.color.transparent
        )
        holder.itemView.setOnClickListener {
            if (selectionMode) {
                toggleSelect(conv)
            } else {
                actions.onOpen(conv)
            }
        }
        holder.itemView.setOnLongClickListener {
            if (!selectionMode) {
                selectionMode = true
                selectedIds.add(conv.id)
                notifyDataSetChanged()
                onSelectionChanged?.invoke()
            }
            true
        }
        holder.check.setOnClickListener { toggleSelect(conv) }
    }

    private fun toggleSelect(conv: Conversation) {
        if (selectedIds.contains(conv.id)) selectedIds.remove(conv.id)
        else selectedIds.add(conv.id)
        notifyDataSetChanged()
        onSelectionChanged?.invoke()
    }

    override fun getItemCount(): Int = items.size

    private fun formatTime(millis: Long): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = millis }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        return when {
            sameDay -> timeFmt.format(then.time)
            isYesterday -> "昨天 ${timeFmt.format(then.time)}"
            else -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(then.time)
        }
    }
}
