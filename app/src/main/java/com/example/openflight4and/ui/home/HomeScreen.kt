package com.example.openflight4and.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.openflight4and.R
import com.example.openflight4and.ui.LocalAppRepository
import com.example.openflight4and.ui.components.GlassPanel
import com.example.openflight4and.ui.components.MapOverlayPalette
import com.example.openflight4and.ui.components.RealFlightMap
import com.example.openflight4and.ui.components.rememberMapOverlayPalette
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.rememberCameraPositionState

private const val HomeMapZoom = 10f
private const val HomePanelAlpha = 0.6f
private const val HomeMutedTextAlpha = 0.72f
private const val HomeStartButtonAlpha = 0.4f
private val HomeLandscapePadding = 16.dp
private val HomePortraitPadding = 24.dp
private val HomeTicketPanelHorizontalPadding = 14.dp
private val HomeTicketPanelVerticalPadding = 10.dp
private val HomeTicketPanelSpacing = 10.dp
private val HomeLandscapePanelSpacing = 20.dp
private val HomeLandscapeMenuWidth = 340.dp
private val HomeLandscapeStartButtonMaxWidth = 260.dp
private val HomeButtonShape = RoundedCornerShape(12.dp)
private val HomeMenuItemHorizontalPadding = 20.dp
private val HomeMenuItemVerticalPadding = 16.dp
private val HomeMenuItemIconSize = 24.dp
private val HomeMenuItemSpacing = 16.dp
private val HomeSectionSpacing = 24.dp

@Composable
fun HomeScreen(
    onNavigateToNewFlight: () -> Unit,
    onNavigateToHistory: () -> Unit,
    onNavigateToTrend: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToTickets: () -> Unit
) {
    val repository = LocalAppRepository.current
    val configuration = LocalConfiguration.current
    val viewModel: HomeViewModel = viewModel(
        factory = HomeViewModel.Factory(repository)
    )
    val uiState by viewModel.uiState.collectAsState()
    val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp

    val overlayPalette = rememberMapOverlayPalette(uiState.mapOverlayStyle)
    val labelCurrentLocation = stringResource(R.string.home_current_location)
    val labelTotalFlights = stringResource(R.string.home_total_flights_format, uiState.totalFlights)
    val labelTickets = stringResource(R.string.home_tickets)
    val labelStartFlight = stringResource(R.string.home_start_flight)
    val labelFlightHistory = stringResource(R.string.home_flight_history)
    val labelTrends = stringResource(R.string.home_trends)
    val labelSettings = stringResource(R.string.home_settings)

    val currentAirport = uiState.currentAirport
    val cameraPositionState = rememberCameraPositionState {
        position = CameraPosition.fromLatLngZoom(
            LatLng(currentAirport.latitude, currentAirport.longitude),
            HomeMapZoom
        )
    }

    LaunchedEffect(currentAirport.iata, currentAirport.latitude, currentAirport.longitude) {
        cameraPositionState.position = CameraPosition.fromLatLngZoom(
            LatLng(currentAirport.latitude, currentAirport.longitude),
            HomeMapZoom
        )
    }

    RealFlightMap(
        cameraPositionState = cameraPositionState,
        mapStyle = uiState.mapStyle,
        isInteractive = true,
        useDarkOverlay = false,
        overlayContent = {
            if (isLandscape) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(HomeLandscapePadding)
                        .systemBarsPadding(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    ) {
                        HomeLocationHeader(
                            modifier = Modifier.align(Alignment.TopStart),
                            currentLocationLabel = labelCurrentLocation,
                            locationDisplayText = uiState.locationDisplayText,
                            totalFlightsLabel = labelTotalFlights,
                            locationTextStyle = MaterialTheme.typography.headlineLarge,
                            overlayPalette = overlayPalette
                        )

                        HomeTicketBadge(
                            modifier = Modifier.align(Alignment.BottomStart),
                            ticketsLabel = labelTickets,
                            ticketBalance = uiState.ticketBalance,
                            overlayPalette = overlayPalette,
                            onClick = onNavigateToTickets
                        )
                    }

                    GlassPanel(
                        modifier = Modifier
                            .padding(start = HomeLandscapePanelSpacing)
                            .width(HomeLandscapeMenuWidth)
                            .fillMaxHeight(),
                        backgroundColor = Color.White.copy(alpha = HomePanelAlpha),
                        borderColor = overlayPalette.panelBorder
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxHeight()
                                .padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            HomeMenuList(
                                historyLabel = labelFlightHistory,
                                trendsLabel = labelTrends,
                                settingsLabel = labelSettings,
                                overlayPalette = overlayPalette,
                                onNavigateToHistory = onNavigateToHistory,
                                onNavigateToTrend = onNavigateToTrend,
                                onNavigateToSettings = onNavigateToSettings
                            )

                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                HomeStartFlightButton(
                                    label = labelStartFlight,
                                    onClick = onNavigateToNewFlight,
                                    modifier = Modifier
                                        .widthIn(max = HomeLandscapeStartButtonMaxWidth)
                                        .fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(HomePortraitPadding)
                        .systemBarsPadding(),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        HomeLocationHeader(
                            modifier = Modifier.weight(1f),
                            currentLocationLabel = labelCurrentLocation,
                            locationDisplayText = uiState.locationDisplayText,
                            totalFlightsLabel = labelTotalFlights,
                            locationTextStyle = MaterialTheme.typography.displayMedium,
                            overlayPalette = overlayPalette
                        )

                        HomeTicketBadge(
                            ticketsLabel = labelTickets,
                            ticketBalance = uiState.ticketBalance,
                            overlayPalette = overlayPalette,
                            onClick = onNavigateToTickets
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(HomeSectionSpacing)) {
                        HomeStartFlightButton(
                            label = labelStartFlight,
                            onClick = onNavigateToNewFlight,
                            modifier = Modifier.fillMaxWidth()
                        )

                        GlassPanel(
                            modifier = Modifier.fillMaxWidth(),
                            backgroundColor = Color.White.copy(alpha = HomePanelAlpha),
                            borderColor = overlayPalette.panelBorder
                        ) {
                            HomeMenuList(
                                modifier = Modifier.padding(vertical = 8.dp),
                                historyLabel = labelFlightHistory,
                                trendsLabel = labelTrends,
                                settingsLabel = labelSettings,
                                overlayPalette = overlayPalette,
                                onNavigateToHistory = onNavigateToHistory,
                                onNavigateToTrend = onNavigateToTrend,
                                onNavigateToSettings = onNavigateToSettings
                            )
                        }
                    }
                }
            }
        }
    )
}

@Composable
private fun HomeLocationHeader(
    currentLocationLabel: String,
    locationDisplayText: String,
    totalFlightsLabel: String,
    locationTextStyle: TextStyle,
    overlayPalette: MapOverlayPalette,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = currentLocationLabel,
            style = MaterialTheme.typography.labelMedium,
            color = overlayPalette.secondaryText
        )
        Text(
            text = locationDisplayText,
            style = locationTextStyle,
            fontWeight = FontWeight.Bold,
            color = overlayPalette.primaryText
        )
        Text(
            text = totalFlightsLabel,
            style = MaterialTheme.typography.titleMedium,
            color = overlayPalette.accentText
        )
    }
}

@Composable
private fun HomeTicketBadge(
    ticketsLabel: String,
    ticketBalance: Int,
    overlayPalette: MapOverlayPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    GlassPanel(
        modifier = modifier.clickable(onClick = onClick),
        backgroundColor = Color.White.copy(alpha = HomePanelAlpha),
        borderColor = overlayPalette.panelBorder
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = HomeTicketPanelHorizontalPadding,
                vertical = HomeTicketPanelVerticalPadding
            ),
            horizontalArrangement = Arrangement.spacedBy(HomeTicketPanelSpacing),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.ConfirmationNumber,
                contentDescription = null,
                tint = Color.Black
            )
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = ticketsLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.Black.copy(alpha = HomeMutedTextAlpha)
                )
                Text(
                    text = "$ticketBalance",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.Black
                )
            }
        }
    }
}

@Composable
private fun HomeStartFlightButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = HomeButtonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = HomeStartButtonAlpha),
            contentColor = Color.Black
        )
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = Color.Black
        )
    }
}

@Composable
private fun HomeMenuList(
    historyLabel: String,
    trendsLabel: String,
    settingsLabel: String,
    overlayPalette: MapOverlayPalette,
    onNavigateToHistory: () -> Unit,
    onNavigateToTrend: () -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        HomeMenuItem(
            icon = Icons.Default.History,
            title = historyLabel,
            onClick = onNavigateToHistory,
            textColor = Color.Black,
            iconTint = Color.White,
            chevronTint = overlayPalette.secondaryText
        )
        HorizontalDivider(color = overlayPalette.divider)
        HomeMenuItem(
            icon = Icons.Default.Timeline,
            title = trendsLabel,
            onClick = onNavigateToTrend,
            textColor = Color.Black,
            iconTint = Color.White,
            chevronTint = overlayPalette.secondaryText
        )
        HorizontalDivider(color = overlayPalette.divider)
        HomeMenuItem(
            icon = Icons.Default.Settings,
            title = settingsLabel,
            onClick = onNavigateToSettings,
            textColor = Color.Black,
            iconTint = Color.White,
            chevronTint = overlayPalette.secondaryText
        )
    }
}

@Composable
fun HomeMenuItem(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
    textColor: Color,
    iconTint: Color,
    chevronTint: Color
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = HomeMenuItemHorizontalPadding, vertical = HomeMenuItemVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(HomeMenuItemIconSize)
            )
            Spacer(modifier = Modifier.width(HomeMenuItemSpacing))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = textColor
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = chevronTint
        )
    }
}
