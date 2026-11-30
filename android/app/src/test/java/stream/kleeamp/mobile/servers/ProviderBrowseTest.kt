package stream.kleeamp.mobile.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import stream.kleeamp.mobile.model.Station
import stream.kleeamp.mobile.model.StationSource

class ProviderBrowseTest {

    @Test fun providerAccountIdComesFromTheStationId() {
        val song = Station(
            id = "prov:7:track-9",
            name = "track",
            url = "provider://7/track-9",
            source = StationSource.Provider,
        )
        assertEquals("7", song.providerAccountId())
    }

    @Test fun anEmptyAccountIdIsNoTarget() {
        val song = Station(
            id = "prov::track-9",
            name = "track",
            url = "provider://7/track-9",
            source = StationSource.Provider,
        )
        assertNull(song.providerAccountId())
    }

    @Test fun nonProviderStationsHaveNoAccountId() {
        val song = Station(
            id = "local:1",
            name = "track",
            url = "file:///x/track.mp3",
            source = StationSource.Local,
        )
        assertNull(song.providerAccountId())
    }
}
