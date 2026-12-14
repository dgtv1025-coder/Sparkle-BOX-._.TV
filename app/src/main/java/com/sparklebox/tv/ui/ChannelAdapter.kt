package com.sparklebox.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.sparklebox.tv.R
import com.sparklebox.tv.model.Channel

class ChannelAdapter(
    private var channels: List<Channel>,
    private var activeChannelId: String,
    private val onChannelClick: (Channel) -> Unit,
    private val onChannelLongClick: (Channel) -> Unit
) : RecyclerView.Adapter<ChannelAdapter.ChannelViewHolder>() {

    class ChannelViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvNumber: TextView = view.findViewById(R.id.tvChannelNumber)
        val tvName: TextView = view.findViewById(R.id.tvChannelName)
        val tvCategory: TextView = view.findViewById(R.id.tvChannelCategory)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_channel, parent, false)
        return ChannelViewHolder(view)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        val channel = channels[position]
        holder.tvNumber.text = channel.number.toString()
        holder.tvName.text = channel.name
        holder.tvCategory.text = channel.category

        holder.itemView.isSelected = (channel.id == activeChannelId)

        holder.itemView.setOnClickListener {
            onChannelClick(channel)
        }

        holder.itemView.setOnLongClickListener {
            onChannelLongClick(channel)
            true
        }
    }

    override fun getItemCount(): Int = channels.size

    fun updateList(newList: List<Channel>, currentId: String) {
        channels = newList
        activeChannelId = currentId
        notifyDataSetChanged()
    }
}
