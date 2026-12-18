package br.com.fabio.ritmoalerta.nativo;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(NativeAlertPlugin.class);
        registerPlugin(NativeRunPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
