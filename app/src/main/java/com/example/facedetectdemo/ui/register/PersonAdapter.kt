package com.example.facedetectdemo.ui.register

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.facedetectdemo.R

class PersonAdapter(
    private var personList: List<String>,
    private val onEditClick: (String) -> Unit,
    private val onDeleteClick: (String) -> Unit
) : RecyclerView.Adapter<PersonAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvAvatar: TextView = view.findViewById(R.id.tvAvatar)
        val tvName: TextView = view.findViewById(R.id.tvName)
        val btnEdit: Button = view.findViewById(R.id.btnEdit)
        val btnDelete: Button = view.findViewById(R.id.btnDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_person, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val name = personList[position]
        holder.tvName.text = name
        // 取第一个字作为头像
        holder.tvAvatar.text = if (name.isNotEmpty()) name.substring(0, 1) else "?"

        holder.btnEdit.setOnClickListener { onEditClick(name) }
        holder.btnDelete.setOnClickListener { onDeleteClick(name) }
    }

    override fun getItemCount() = personList.size

    fun updateData(newList: List<String>) {
        personList = newList
        notifyDataSetChanged()
    }
}