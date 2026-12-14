package com.example.facedetectdemo.ui.register

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.facedetectdemo.R
import com.example.facedetectdemo.data.FaceRepository
import com.example.facedetectdemo.ui.camera.CameraFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText

class RegisterFragment : Fragment() {

    private lateinit var etName: TextInputEditText
    private lateinit var btnRegister: MaterialButton
    private lateinit var btnClearAll: MaterialButton
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: PersonAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.fragment_register, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // 绑定视图
        etName = view.findViewById(R.id.etName)
        btnRegister = view.findViewById(R.id.btnRegister)
        btnClearAll = view.findViewById(R.id.btnClearAll)
        recyclerView = view.findViewById(R.id.recyclerView)

        // 初始化 RecyclerView
        recyclerView.layoutManager = LinearLayoutManager(context)
        adapter = PersonAdapter(emptyList(),
            onEditClick = { name -> showEditDialog(name) },
            onDeleteClick = { name -> showDeleteDialog(name) }
        )
        recyclerView.adapter = adapter

        // 初始加载列表
        refreshList()

        // 注册按钮点击事件
        btnRegister.setOnClickListener {
            val name = etName.text?.toString()?.trim() ?: ""

            if (name.isEmpty()) {
                Toast.makeText(context, "请输入姓名", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (FaceRepository.registeredFaces.containsKey(name)) {
                Toast.makeText(context, "该姓名已存在，请使用其他名字", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // 从预览页获取当前提取到的特征
            val feature = CameraFragment.currentFrameFeature
            if (feature == null) {
                Toast.makeText(context, "未捕获到人脸特征，请去实时预览页对准镜头后再回来", Toast.LENGTH_LONG).show()
            } else {
                FaceRepository.register(name, feature)
                Toast.makeText(context, "注册成功: $name", Toast.LENGTH_SHORT).show()
                etName.setText("")
                refreshList()
            }
        }

        // 清空全部按钮点击事件
        btnClearAll.setOnClickListener {
            if (FaceRepository.registeredFaces.isEmpty()) {
                Toast.makeText(context, "当前没有数据", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            AlertDialog.Builder(requireContext())
                .setTitle("危险操作")
                .setMessage("确定要清空所有已注册的人脸数据吗？此操作不可恢复。")
                .setPositiveButton("确定清空") { _, _ ->
                    FaceRepository.clearAll()
                    refreshList()
                    Toast.makeText(context, "已清空所有数据", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    // 刷新列表数据
    private fun refreshList() {
        val names = FaceRepository.registeredFaces.keys.toList()
        adapter.updateData(names)
    }

    // 弹出编辑姓名对话框
    // 弹出编辑姓名对话框
    private fun showEditDialog(oldName: String) {
        val builder = AlertDialog.Builder(requireContext())
        builder.setTitle("修改姓名")

        // 1. 动态创建一个普通的 EditText，不要用 TextInputEditText
        val input = android.widget.EditText(requireContext())
        input.setText(oldName)
        input.setPadding(40, 30, 40, 30)

        // 2. 使用 GradientDrawable 画一个精美的圆角描边背景
        val bg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 30f // 圆角大小
            setStroke(2, android.graphics.Color.parseColor("#BDBDBD")) // 灰色边框
            setColor(android.graphics.Color.TRANSPARENT) // 背景透明
        }
        input.background = bg // 替换掉默认的下划线

        // 3. 外面套一个布局加一下边距，防止贴边
        val container = android.widget.FrameLayout(requireContext())
        val params = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
        )
        params.setMargins(60, 30, 60, 0) // 左右边距
        container.addView(input, params)

        builder.setView(container)

        builder.setPositiveButton("保存") { _, _ ->
            val newName = input.text?.toString()?.trim() ?: ""
            if (newName.isNotEmpty() && newName != oldName) {
                val success = FaceRepository.updateName(oldName, newName)
                if (success) {
                    Toast.makeText(context, "修改成功", Toast.LENGTH_SHORT).show()
                    refreshList()
                } else {
                    Toast.makeText(context, "修改失败：新姓名可能已存在", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.setNegativeButton("取消", null)
        builder.show()
    }

    // 弹出删除确认对话框
    private fun showDeleteDialog(name: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("删除确认")
            .setMessage("确定要删除【$name】的人脸数据吗？")
            .setPositiveButton("删除") { _, _ ->
                FaceRepository.delete(name)
                Toast.makeText(context, "已删除: $name", Toast.LENGTH_SHORT).show()
                refreshList()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}