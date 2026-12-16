package org.openpowerwatch.sync;

import android.app.Activity;
import android.os.Bundle;

// ВАЖНО: Этот импорт нужен, чтобы сборка видела SyncEngine.Listener
import org.openpowerwatch.sync.SyncEngine; 

public class MainActivity extends Activity {

    // Статическое поле для связи с Worker'ом
    public static SyncEngine.Listener uiHook;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
    }
}
