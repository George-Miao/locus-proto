package dev.miao.locus

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

internal enum class LocusSymbol(@get:DrawableRes val drawable: Int) {
    Back(R.drawable.ic_arrow_back),
    Board(R.drawable.ic_memory),
    CurrentLocation(R.drawable.ic_current_location),
    Layers(R.drawable.ic_layers),
    Area(R.drawable.ic_aspect_ratio),
    Map(R.drawable.ic_map),
    Close(R.drawable.ic_close),
    Sync(R.drawable.ic_sync),
    Bluetooth(R.drawable.ic_bluetooth),
    Usb(R.drawable.ic_usb),
    Disconnected(R.drawable.ic_link_off),
    Battery(R.drawable.ic_battery_5_bar),
    Satellite(R.drawable.ic_satellite_alt),
    Storage(R.drawable.ic_sd_card),
    Warning(R.drawable.ic_warning_amber),
    Download(R.drawable.ic_file_download),
    SelectAll(R.drawable.ic_select_all),
    DoneAll(R.drawable.ic_done_all),
    Ascending(R.drawable.ic_arrow_upward),
    Descending(R.drawable.ic_arrow_downward),
    More(R.drawable.ic_more_vert),
    Delete(R.drawable.ic_delete),
    Streets(R.drawable.ic_signpost),
    Terrain(R.drawable.ic_terrain),
}

@Composable
internal fun LocusIcon(symbol: LocusSymbol, description: String? = null, modifier: Modifier = Modifier) {
    Icon(painterResource(symbol.drawable), description, modifier)
}
