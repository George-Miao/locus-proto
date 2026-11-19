package dev.miao.locus

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink

@Composable
internal fun MapAcknowledgements() {
    DashboardCard {
        DashboardHeading("Acknowledgements")
        if (BuildConfig.GOOGLE_MAPS_CONFIGURED) Credit("Online map", "Google Maps", "https://www.google.com/intl/en/help/legalnotices_maps/")
        Credit("World map", "Natural Earth", "https://www.naturalearthdata.com/about/terms-of-use/")
        Credit("Roads", "U.S. Census Bureau, TIGER/Line 2024", "https://www.census.gov/geographies/mapping-files/time-series/geo/tiger-line-file.2024.html")
    }
}

@Composable
private fun Credit(source: String, name: String, url: String) {
    val link = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    Text(buildAnnotatedString {
        append("$source: ")
        withLink(LinkAnnotation.Url(url, link)) { append(name) }
    }, style = MaterialTheme.typography.bodyMedium)
}
