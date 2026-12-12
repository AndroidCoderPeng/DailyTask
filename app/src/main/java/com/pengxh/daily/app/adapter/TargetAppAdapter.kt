package com.pengxh.daily.app.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.pengxh.daily.app.R
import com.pengxh.daily.app.model.TargetAppInfo

class TargetAppAdapter(private val apps: List<TargetAppInfo>) :
    RecyclerView.Adapter<TargetAppAdapter.ViewHolder>() {

    var selectedPosition: Int = RecyclerView.NO_POSITION
        private set

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val iconView: ImageView = view.findViewById(R.id.iconView)
        val labelView: TextView = view.findViewById(R.id.labelView)
        val pkgView: TextView = view.findViewById(R.id.packageView)
        val radioButton: RadioButton = view.findViewById(R.id.radioButton)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(
            R.layout.item_target_app_rv_l, parent, false
        )
        return ViewHolder(view)
    }

    override fun getItemCount(): Int = apps.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = apps[position]
        holder.iconView.setImageDrawable(item.icon)
        holder.labelView.text = item.label
        holder.pkgView.text = item.packageName
        holder.radioButton.isChecked = position == selectedPosition
        holder.itemView.setOnClickListener {
            selectAt(holder.bindingAdapterPosition)
        }
    }

    fun selectAt(position: Int) {
        val old = selectedPosition
        selectedPosition = position
        if (old != RecyclerView.NO_POSITION) notifyItemChanged(old)
        if (position != RecyclerView.NO_POSITION) notifyItemChanged(position)
    }
}