package com.example.facedetectdemo

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.example.facedetectdemo.data.FaceRepository
import com.example.facedetectdemo.ui.camera.CameraFragment
import com.example.facedetectdemo.ui.register.RegisterFragment
import com.example.facedetectdemo.ui.status.StatusFragment
import com.example.facedetectdemo.ui.test.TestFragment
import com.google.android.material.bottomnavigation.BottomNavigationView

class MainActivity : AppCompatActivity() {

    private val cameraFragment = CameraFragment()
    private val registerFragment = RegisterFragment()
    private val statusFragment = StatusFragment()
    private val testFragment = TestFragment()
    private var activeFragment: Fragment = cameraFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        FaceRepository.init(this)

        val bottomNav = findViewById<BottomNavigationView>(R.id.bottom_nav)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().apply {
                add(R.id.fragment_container, testFragment, "4").hide(testFragment)
                add(R.id.fragment_container, statusFragment, "3").hide(statusFragment)
                add(R.id.fragment_container, registerFragment, "2").hide(registerFragment)
                add(R.id.fragment_container, cameraFragment, "1")
                commit()
            }
        }

        bottomNav.setOnItemSelectedListener { item ->
            val targetFragment = when (item.itemId) {
                R.id.nav_camera -> cameraFragment
                R.id.nav_register -> registerFragment
                R.id.nav_status -> statusFragment
                R.id.nav_test -> testFragment
                else -> return@setOnItemSelectedListener false
            }

            if (targetFragment != activeFragment) {
                supportFragmentManager.beginTransaction().apply {
                    hide(activeFragment)
                    show(targetFragment)
                    activeFragment = targetFragment
                }.commit()
            }
            true
        }
    }
}