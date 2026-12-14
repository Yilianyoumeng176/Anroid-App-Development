package com.example.facedetectdemo.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

object FaceRepository {
    private const val PREF_NAME = "FaceDb"
    private lateinit var prefs: SharedPreferences

    // 内存中的特征库：名字 -> 128维特征
    val registeredFaces = mutableMapOf<String, FloatArray>()

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        loadFromLocal()
    }

    // 注册并保存
    fun register(name: String, feature: FloatArray) {
        registeredFaces[name] = feature
        saveToLocal()
    }

    // 删除
    fun delete(name: String) {
        registeredFaces.remove(name)
        saveToLocal()
    }

    // 修改人员姓名
    fun updateName(oldName: String, newName: String): Boolean {
        if (!registeredFaces.containsKey(oldName)) return false
        if (registeredFaces.containsKey(newName)) return false // 新名字已存在

        val feature = registeredFaces.remove(oldName)
        if (feature != null) {
            registeredFaces[newName] = feature
            saveToLocal()
            return true
        }
        return false
    }

    // 转成 JSON 保存
    private fun saveToLocal() {
        val jsonArray = JSONArray()
        for ((name, feature) in registeredFaces) {
            val obj = JSONObject()
            obj.put("name", name)
            val featureArray = JSONArray()
            for (f in feature) featureArray.put(f)
            obj.put("feature", featureArray)
            jsonArray.put(obj)
        }
        prefs.edit().putString("faces", jsonArray.toString()).apply()
    }

    // 从 JSON 读取
    private fun loadFromLocal() {
        registeredFaces.clear()
        val jsonStr = prefs.getString("faces", "[]") ?: "[]"
        try {
            val jsonArray = JSONArray(jsonStr)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val name = obj.getString("name")
                val featureArray = obj.getJSONArray("feature")
                val feature = FloatArray(featureArray.length())
                for (j in 0 until featureArray.length()) {
                    feature[j] = featureArray.getDouble(j).toFloat()
                }
                registeredFaces[name] = feature
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // 清空所有数据
    fun clearAll() {
        registeredFaces.clear()
        saveToLocal()
    }
}