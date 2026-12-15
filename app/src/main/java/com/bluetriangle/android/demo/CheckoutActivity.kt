package com.bluetriangle.android.demo

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.bluetriangle.android.demo.databinding.ActivityCheckoutBinding
class CheckoutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityCheckoutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.buttonContinue.setOnClickListener {
            finish()
        }
    }
}
