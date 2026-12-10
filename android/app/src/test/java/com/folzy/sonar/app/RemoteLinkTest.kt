package com.folzy.sonar.app

import com.folzy.sonar.core.remote.RemotePairLink
import com.folzy.sonar.core.share.SharedList
import com.folzy.sonar.features.account.ApproveLoginLogic
import com.folzy.sonar.features.shortcuts.PlayTarget
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

// `SonarActivity.handleLink` сначала пробует `RemotePairLink.parse`: ссылка привязки пульта — только его, остальные разборы её
// не принимают (иначе в приложении сработали бы два действия); битая ссылка — `null`, то есть молча.

class RemoteLinkTest {
    private val link = "sonar://remote/pair?pc=pc-1&name=Folzy%20PC&host=192.168.1.5&port=53120&code=123456"

    @Test
    fun pairLinkIsParsedAndNotClaimedByOtherParsers() {
        val parsed = assertNotNull(RemotePairLink.parse(link))
        assertEquals("pc-1", parsed.pc.id)
        assertEquals("123456", parsed.code)

        assertNull(ApproveLoginLogic.codeFromLink("sonar", "remote", "/pair"))
        assertNull(PlayTarget.fromLink("sonar", "remote", "/pair"))
        assertNull(SharedList.codeFromLink(link))
    }

    @Test
    fun brokenOrForeignLinksAreIgnored() {
        assertNull(RemotePairLink.parse("sonar://remote/pair?pc=pc-1"))
        assertNull(RemotePairLink.parse("sonar://auth/123456"))
        assertNull(RemotePairLink.parse("https://try-sonar.ru/p/abc"))
    }
}
