package com.folzy.sonar.core.importer

import com.folzy.sonar.app.SocialGraph
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.dm.LiveConnector
import com.folzy.sonar.core.dm.LiveSink
import com.folzy.sonar.core.dm.LiveSocket
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomMember
import com.folzy.sonar.core.social.ProfileViewer
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Изолированный клиент. Ни один HTTP-запрос или кадр не выходит из процесса.
 * Ведущий блокирует гостя при открытом треде и комнате, а отдельный кадр комнаты теряется. */
internal suspend fun checkSocial(directory: File): String = withContext(Dispatchers.Main) {
    val offline = MutableStateFlow(true)
    val blocked = AtomicBoolean()
    val calls = AtomicInteger()
    val roomReads = AtomicInteger()
    val connected = CompletableDeferred<LiveSink>()
    val room = RoomCore.newRoom("room1", RoomMember("host"), emptyList(), 1000)
    val shared = SonarJson.encodeToString(Room.serializer(), room.copy(members = room.members + RoomMember("guest")))
    val message = """{"id":"m1","thread_id":"t1","from":"guest","text":"abc","attachments":[],"sent_at":1,"deleted":false}"""
    val reaction = """{"id":"i1","kind":"reaction","from":{"username":"host"},"created_at":1,"updated_at":1}"""
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath.removePrefix("/api/")
        check(request.url.host == "studio.invalid")
        check(request.header("Authorization") == "Bearer studio")
        calls.incrementAndGet()
        val body = when (path) {
            "config" -> """{"room_limit":{"free":4,"deep":8}}"""
            "friends/preview/guest" -> """{"username":"guest"}"""
            "friends/preview/friend" -> """{"username":"guest","likes":{"count":2,"tracks":[]}}"""
            "friends/preview/friend/likes" -> """{"count":2,"tracks":[{"ref":"sc:2","title":"Studio","artist":"Demo"}]}"""
            "friends/preview/blocked" -> """{"visible":false}"""
            "users/host/taste" -> """{"percent":28,"level":"low","tracks":[{"ref":"sc:2","title":"Studio","artist":"Demo"}]}"""
            "rooms" -> {
                roomReads.incrementAndGet()
                if (blocked.get()) """{"rooms":[],"invites":[]}""" else """{"rooms":[$shared],"invites":[]}"""
            }
            "dm/threads" -> if (blocked.get()) """{"threads":[]}""" else
                """{"threads":[{"id":"t1","peer":{"username":"host"},"last":$message,"unread":0,"my_read_at":2,"peer_read_at":0}]}"""
            "dm/threads/t1/messages" -> """{"messages":[$message]}"""
            "friends" -> if (blocked.get()) """{"friends":[]}""" else """{"friends":[{"username":"host"}]}"""
            "friends/now" -> """{"now":4,"friends":[]}"""
            "inbox" -> """{"items":[]}"""
            "friends/requests" -> """{"incoming":[],"outgoing":[]}"""
            else -> error("Неожиданный путь $path")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(200).body(body.toResponseBody()).build()
    }.build()
    val base = { "https://studio.invalid/api" }
    val vault = SessionVault(InMemorySecretStore()).also { it.save("studio", """{"login":"guest","number":1}""") }
    val api = ApiClient(vault, base, http)
    val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val graph = SocialGraph(
        api = { api }, scope = worker, filesDir = directory, hasSession = { true }, sessionToken = { "studio" },
        username = { "guest" }, baseUrl = base, syncNow = {}, startsInForeground = { true }, log = {},
        music = { error("Каталог не нужен") }, library = { error("Медиатека не нужна") }, mainScope = main,
        offline = offline,
        connector = LiveConnector { _, _, sink ->
            connected.complete(sink)
            object : LiveSocket {
                override fun send(text: String) = true
                override fun close() = Unit
            }
        },
    )
    try {
        withTimeout(15_000) {
            val friends = graph.friends
            check(!friends.available)
            friends.refresh()
            check(calls.get() == 0)
            offline.value = false
            check(friends.preview(ProfileViewer.Guest, "guest")!!.likes == null)
            check(friends.preview(ProfileViewer.Friend, "guest")!!.likes!!.count == 2)
            check(friends.previewLikes(ProfileViewer.Friend, 1).tracks.single().ref == "sc:2")
            check(friends.preview(ProfileViewer.Blocked, "guest") == null)
            check(friends.taste("host")!!.tracks.single().ref == "sc:2")
            friends.refresh()
            check(friends.list.value?.single()?.username == "host")
            val dm = graph.dm
            dm.start()
            val socket = connected.await()
            socket.onOpen()
            dm.setOpenThread("t1")
            dm.loadThread("t1")
            check(dm.state.value.timeline("t1").isNotEmpty())
            val rooms = graph.rooms
            while (rooms.room.value?.id != "room1") delay(25)
            socket.onText("""{"type":"inbox.item","item":$reaction}""")
            check(graph.inbox.toast.value?.id == "i1")
            socket.onText("""{"type":"room.invite","room_id":"room2","from":"third"}""")
            while (rooms.invites.value.isEmpty()) delay(25)
            val old = graph.roomToasts.value!!.actions.single()
            val before = roomReads.get()
            blocked.set(true)
            socket.onText("""{"type":"social.changed","peer":"host"}""")
            while (rooms.room.value != null || roomReads.get() <= before || rooms.invites.value.isNotEmpty()) delay(25)
            old.run()
            delay(200)
            check(rooms.room.value == null)
            check(friends.list.value.isNullOrEmpty())
            check(graph.inbox.toast.value == null && graph.inbox.items.value.isEmpty())
            check(dm.state.value.messages.isEmpty() && dm.state.value.threads.isEmpty())
            check(!dm.send("t1", "late", emptyList()))
            "social offline=0 preview=3 likes=1 shared=1 socket=1 lostRoomState=true rooms=${roomReads.get()} http=${calls.get()}"
        }
    } finally {
        main.cancel()
        worker.cancel()
        graph.dm.stopAndForget()
    }
}
