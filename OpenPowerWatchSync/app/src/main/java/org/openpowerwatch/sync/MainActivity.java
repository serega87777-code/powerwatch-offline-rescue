package org.openpowerwatch.sync;

import android.app.Activity;
import android.os.Bundle;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Убедитесь, что layout activity_main.xml существует в папке res/layout
        setContentView(R.layout.activity_main);
    }
}
