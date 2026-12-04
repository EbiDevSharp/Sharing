package com.ammar.sharing.services;

import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import androidx.annotation.RequiresApi;

import com.ammar.sharing.common.SharedInfo;

/** Quick Settings Tile to start/stop the Sharing server without opening the app. */
@RequiresApi(api = Build.VERSION_CODES.N)
public class SharingTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        syncTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        Intent intent = new Intent(this, ServerService.class);
        intent.setAction(ServerService.ACTION_TOGGLE_SERVER);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !SharedInfo.sIsWebServerOn) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        SharedInfo.sIsWebServerOn = !SharedInfo.sIsWebServerOn;
        syncTileState();
    }

    private void syncTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setState(SharedInfo.sIsWebServerOn ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.updateTile();
    }
}
