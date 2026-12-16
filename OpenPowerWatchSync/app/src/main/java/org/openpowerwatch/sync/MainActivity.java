package org.openpowerwatch.sync;

import android.app.Activity;
import android.os.Bundle;

public class MainActivity extends Activity {

    // Эта строка нужна, чтобы AutoSyncWorker мог передавать данные в интерфейс
    public static SyncEngine.Listener uiHook;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
    }
}
