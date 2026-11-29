package stream.kleeamp.mobile.player

import org.junit.Assert.assertSame
import org.junit.Test
import stream.kleeamp.mobile.chrome.KleeampIcons
import stream.kleeamp.mobile.play.RepeatMode as Repeat

class RepeatIconTest {

    @Test fun offAndAllWearTheLoopAndOneWearsTheDot() {
        assertSame(KleeampIcons.Repeat, repeatIcon(Repeat.Off))
        assertSame(KleeampIcons.Repeat, repeatIcon(Repeat.All))
        assertSame(KleeampIcons.RepeatOne, repeatIcon(Repeat.One))
    }
}
