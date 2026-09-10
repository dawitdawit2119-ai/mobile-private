package com.example.payload;

import android.content.Context;
import android.widget.Toast;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;

public class DynamicPayload {
    public void execute(Context context, String args) {
        Log.d("DynamicPayload", "Executing dynamic payload with args: " + args);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(context, "💥 DYNAMIC PAYLOAD EXECUTED! " + args, Toast.LENGTH_LONG).show();
            }
        });
    }
}
