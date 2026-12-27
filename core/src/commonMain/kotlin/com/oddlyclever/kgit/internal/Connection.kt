package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.refused
import com.oddlyclever.kgit.tooLarge
import com.oddlyclever.kgit.unsupported
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A reference as a server lists it. */
internal class RemoteReference(
    val name: String,
    /** Null for a branch that has no commit yet, which only `HEAD` can lead to. */
    val id: ObjectId?,
    val symbolicTarget: String?,
    /** What an annotated tag finally names. */
    val peeled: ObjectId?,
)

/** What to ask a server for in a fetch. */
internal class FetchRequest(
    val wants: Collection<ObjectId>,
    val haves: Collection<ObjectId> = emptyList(),
    /** `blob:none` for a partial clone. */
    val filter: String? = null,
    /** Whether to have the annotated tags of what is sent sent as well. */
    val includeTags: Boolean = false,
    /** The commits a shallow repository's history stops at, which the server must not send what lies beyond. */
    val shallow: Collection<ObjectId> = emptyList(),
    /** How far back to cut the history: git's `deepen`, `deepen-since` and `deepen-relative` lines, as they are sent. */
    val deepen: List<String> = emptyList(),
) {
    /** Whether the server is to say where the history it sends stops. */
    val cuts: Boolean get() = shallow.isNotEmpty() || deepen.isNotEmpty()
}

/** What a fetch brought: what [receive][Connection.fetch] made of the pack, and where the server says history now stops. */
internal class Fetched<T>(
    val value: T,
    /** Commits whose parents the server did not send, and that start a cut here. */
    val shallow: Set<ObjectId>,
    /** Commits that started a cut here, whose parents the server has now sent. */
    val unshallow: Set<ObjectId>,
)

/** One change to a reference a push asks for: from [old] to [new], null for none, so a deletion has no [new]. */
internal class PushCommand(val name: String, val old: ObjectId?, val new: ObjectId?)

/** Where bytes go, as a pack is written. */
internal fun interface ByteSink {
    suspend fun write(bytes: ByteArray, from: Int, to: Int)
}

/** Which of git's two services a conversation is with: fetching from the server, or pushing to it. */
internal enum class Service(val text: String) {
    /** Fetching, in protocol version 2, or version 0 where the server speaks nothing newer. */
    UploadPack("git-upload-pack"),

    /** Pushing, in protocol version 0, the only version git pushes with over HTTP. */
    ReceivePack("git-receive-pack"),
}

/**
 * One conversation with a server in git's protocol, over HTTPS or SSH: for fetching, version 2, what it can do, then its
 * references and the objects asked for, or version 0 where the server speaks nothing newer, its references and what it
 * can do at once, then the objects asked for; for pushing, version 0, its references and what it can do, then the
 * changes and the objects they need. Opened for one clone, fetch, read or push, and closed after it, with the
 * credentials it was given. How the messages travel is the [Wire]'s.
 */
internal class Connection private constructor(
    private val wire: Wire,
    private val limits: GitLimits,
    private val service: Service,
) {
    /** Whether the server is waiting to be asked for something, as one spoken to over a stream does until it is told not to. */
    private var awaited = true

    private val capabilities = HashMap<String, String?>()

    /** For fetching: 2, or 0 when the server answered with version 0's (or 1's) list of references. */
    var version: Int = 2
        private set

    /** For fetching in version 0: the references the server listed first, which version 2 asks for instead. */
    private var listedFirst: List<RemoteReference> = emptyList()

    /** For a push: the server's references as it listed them first. */
    var advertised: List<RemoteReference> = emptyList()
        private set

    /** For a push: objects the server says it has besides its references, as `.have` lines. */
    var alsoHas: Set<ObjectId> = emptySet()
        private set

    /** For a push: whether the server offers [capability], such as `delete-refs`. */
    fun offers(capability: String): Boolean = capability in capabilities

    /** Whether the server can leave out what a partial clone does not want. */
    val filters: Boolean get() = if (version == 0) "filter" in capabilities else capabilities["fetch"]?.split(' ')?.contains("filter") == true

    /** Whether the server can cut the history it sends, for a shallow clone. */
    val cuts: Boolean get() = if (version == 0) "shallow" in capabilities else capabilities["fetch"]?.split(' ')?.contains("shallow") == true

    /** The server's references whose names begin with any of [prefixes], or all of them for none, with what tags finally name and where `HEAD` leads. */
    suspend fun references(prefixes: List<String>): List<RemoteReference> {
        // No prefix is every reference, as version 2's ls-refs gives them without one.
        if (version == 0) return listedFirst.filter { reference -> prefixes.isEmpty() || prefixes.any { reference.name.startsWith(it) } }
        val body = command("ls-refs") {
            line("peel")
            line("symrefs")
            if (capabilities["ls-refs"]?.split(' ')?.contains("unborn") == true) line("unborn")
            prefixes.forEach { line("ref-prefix $it") }
        }
        return wire.ask(body) { input ->
            val packets = PacketReader(input, "The server's list of references")
            buildList {
                while (true) {
                    val packet = packets.line()
                    if (packet == Packet.Flush || packet == Packet.End) break
                    if (packet !is Packet.Data) damaged("The server's list of references is not in git's protocol")
                    if (size == limits.maxReferences) tooLarge("The server lists more than ${limits.maxReferences} references")
                    reference(packet.text)?.let(::add)
                }
            }
        }
    }

    /**
     * Asks for objects, and gives the pack the server sends to [receive] as it arrives. Where the request [cuts][FetchRequest.cuts]
     * the history, the result says where the server says it now stops.
     */
    suspend fun <T> fetch(request: FetchRequest, receive: suspend (Source) -> T): Fetched<T> {
        if (request.filter != null && !filters) unsupported("The server does not offer partial clones: it cannot leave out the files' contents")
        if (request.cuts && !cuts) unsupported("The server does not offer shallow clones: it cannot cut the history it sends")
        if (version == 0) return fetchOlder(request, receive)
        val body = command("fetch") {
            line("no-progress")
            line("ofs-delta")
            if (request.includeTags) line("include-tag")
            request.filter?.let { line("filter $it") }
            request.wants.forEach { line("want $it") }
            request.haves.forEach { line("have $it") }
            request.shallow.forEach { line("shallow $it") }
            request.deepen.forEach { line(it) }
            line("done")
        }
        return wire.ask(body) { input ->
            val packets = PacketReader(input, "The server's answer")
            val shallow = HashSet<ObjectId>()
            val unshallow = HashSet<ObjectId>()
            // Sections that come before the pack, of which only where history stops matters.
            while (true) {
                val packet = packets.line()
                if (packet is Packet.Data && packet.text == "packfile") break
                if (packet is Packet.Data && packet.text == "shallow-info") {
                    if (!request.cuts) damaged("The server says where history stops, which it was not asked")
                    cut(packets, shallow, unshallow)
                }
                if (packet == Packet.Flush || packet == Packet.End) damaged("The server's answer has no pack")
            }
            val pack = SideBand(packets)
            val received = receive(pack)
            // Whatever is left of the band, which should be nothing, is read to the end of the answer.
            val rest = ByteArray(1024)
            do {
                val read = pack.read(rest, 0, rest.size)
            } while (read >= 0)
            Fetched(received, shallow, unshallow)
        }
    }

    /**
     * [fetch] in version 0, as git asks when it has nothing to go back and forth about: what is wanted, with
     * what this asks of the server on the first line; where history stops here and how far to cut it; then what is here
     * already, and `done`. The answer is where history now stops when that was asked, one `ACK` or `NAK`, and the pack,
     * in a side band where the server offers one and as it is otherwise.
     */
    private suspend fun <T> fetchOlder(request: FetchRequest, receive: suspend (Source) -> T): Fetched<T> {
        val band = listOf("side-band-64k", "side-band").firstOrNull { it in capabilities }
        val relative = "deepen-relative" in request.deepen
        if (relative && "deepen-relative" !in capabilities) unsupported("The server does not offer to deepen a shallow clone by a number of commits")
        if (request.deepen.any { it.startsWith("deepen-since ") } && "deepen-since" !in capabilities) unsupported("The server does not offer shallow clones cut at a time")
        val asking = buildList {
            band?.let(::add)
            listOf("ofs-delta", "no-progress").filterTo(this) { it in capabilities }
            if (request.includeTags && "include-tag" in capabilities) add("include-tag")
            if (request.cuts) add("shallow")
            if (relative) add("deepen-relative")
            if (request.filter != null) add("filter")
            if ("agent" in capabilities) add("agent=$AGENT")
            if ("object-format" in capabilities) add("object-format=sha1")
        }
        val body = PacketWriter().apply {
            request.wants.forEachIndexed { i, id -> line(if (i == 0) "want $id ${asking.joinToString(" ")}".trimEnd() else "want $id") }
            request.shallow.forEach { line("shallow $it") }
            request.deepen.filter { it != "deepen-relative" }.forEach { line(it) }
            request.filter?.let { line("filter $it") }
            flush()
            request.haves.forEach { line("have $it") }
            line("done")
        }.bytes()
        awaited = false
        return wire.ask(body) { input ->
            val packets = PacketReader(input, "The server's answer")
            val shallow = HashSet<ObjectId>()
            val unshallow = HashSet<ObjectId>()
            var packet = packets.line()
            // Where history stops, when that was asked: `shallow` and `unshallow` lines, ended by one flush, perhaps alone.
            // Lines are counted as read, so that one repeated forever reaches the limit.
            var said = 0
            while (packet is Packet.Data && (packet.text.startsWith("shallow ") || packet.text.startsWith("unshallow "))) {
                if (!request.cuts) damaged("The server says where history stops, which it was not asked")
                if (said++ == limits.maxReferences) tooLarge("The server says history stops at more than ${limits.maxReferences} commits")
                val text = packet.text
                val into = if (text.startsWith("shallow ")) shallow else unshallow
                into += ObjectId.parseOrNull(text.substringAfter(' ')) ?: damaged("The server says history stops at something that is not an object id")
                packet = packets.line()
            }
            if (packet == Packet.Flush && request.cuts) packet = packets.line()
            // Without multi_ack, the server says once whether it found anything in common: `ACK` and the commit, or `NAK`.
            if (packet !is Packet.Data || !(packet.text == "NAK" || packet.text.startsWith("ACK "))) damaged("The server's answer is not in git's protocol")
            val pack: Source = if (band != null) SideBand(packets) else Source { into, from, to ->
                if (input.available == 0 && !input.fill()) {
                    -1
                } else {
                    val count = minOf(to - from, input.available)
                    input.buffer.copyInto(into, from, input.start, input.start + count)
                    input.take(count)
                    count
                }
            }
            val received = receive(pack)
            val rest = ByteArray(1024)
            do {
                val read = pack.read(rest, 0, rest.size)
            } while (read >= 0)
            Fetched(received, shallow, unshallow)
        }
    }

    /** Reads the section that says where history stops: `shallow` and `unshallow` lines, to the delimiter after them. */
    private suspend fun cut(packets: PacketReader, shallow: MutableSet<ObjectId>, unshallow: MutableSet<ObjectId>) {
        var said = 0
        while (true) {
            val packet = packets.line()
            if (packet == Packet.Delimiter) return
            if (packet !is Packet.Data) damaged("The server's answer ends where it says where history stops")
            if (said++ == limits.maxReferences) tooLarge("The server says history stops at more than ${limits.maxReferences} commits")
            val text = packet.text
            val into = when {
                text.startsWith("shallow ") -> shallow
                text.startsWith("unshallow ") -> unshallow
                else -> damaged("The server says where history stops in a way git does not")
            }
            into += ObjectId.parseOrNull(text.substringAfter(' ')) ?: damaged("The server says history stops at something that is not an object id")
        }
    }

    private fun command(name: String, arguments: PacketWriter.() -> Unit): ByteArray = PacketWriter().apply {
        line("command=$name")
        if ("agent" in capabilities) line("agent=$AGENT")
        if ("object-format" in capabilities) line("object-format=sha1")
        delimiter()
        arguments()
        flush()
    }.bytes()

    private fun reference(line: String): RemoteReference? {
        val parts = line.split(' ')
        if (parts.size < 2) damaged("The server listed a reference that is not one")
        val id = if (parts[0] == "unborn") null else ObjectId.parseOrNull(parts[0]) ?: damaged("The server listed a reference with no object id")
        val name = parts[1]
        var target: String? = null
        var peeled: ObjectId? = null
        for (attribute in parts.drop(2)) when {
            attribute.startsWith("symref-target:") -> target = attribute.removePrefix("symref-target:")
            attribute.startsWith("peeled:") -> peeled = ObjectId.parseOrNull(attribute.removePrefix("peeled:")) ?: damaged("The server listed a tag that names no object")
        }
        // A name git would not take, or a symbolic one leading to such a name, is passed over, as git does.
        if (name != "HEAD" && !RefNames.isValid(name)) return null
        if (target != null && !RefNames.isValid(target)) return null
        return RemoteReference(name, id, target, peeled)
    }

    /** Reads what the server says first: what it can do, and in version 0 its references. */
    private suspend fun open() = wire.open { input ->
        when (service) {
            Service.UploadPack -> advertisement(input)
            Service.ReceivePack -> pushAdvertisement(input)
        }
    }

    private suspend fun advertisement(input: Input) {
        val packets = PacketReader(input, "The server's first answer")
        var first = packets.line()
        // Some servers begin with the service's name, as protocol version 0 does.
        if (first is Packet.Data && first.text.startsWith("# service=")) {
            if (packets.line() != Packet.Flush) damaged("The server's first answer is not in git's protocol")
            first = packets.line()
        }
        // Version 1 is version 0 with a line that says so first.
        if (first is Packet.Data && first.text == "version 1") first = packets.line()
        if (first !is Packet.Data || first.text != "version 2") return olderAdvertisement(packets, first)
        var said = 0
        while (true) {
            val packet = packets.line()
            if (packet == Packet.Flush) break
            if (packet !is Packet.Data) damaged("The server's first answer is not in git's protocol")
            if (said++ == MOST_CAPABILITIES) tooLarge("The server says it can do more than $MOST_CAPABILITIES things")
            val text = packet.text
            capabilities[text.substringBefore('=')] = if ('=' in text) text.substringAfter('=') else null
        }
        val format = capabilities["object-format"]
        if (format != null && format != "sha1") unsupported("The repository names its objects with $format, and kgit reads SHA-1")
        if ("ls-refs" !in capabilities || "fetch" !in capabilities) unsupported("The server does not offer to list references and fetch them")
    }

    /**
     * Reads what a server that speaks only version 0 lists first for fetching, beginning at [first]: its references, the
     * first with what it can do after a NUL, where `HEAD` leads among them as `symref=HEAD:…`, each annotated tag again
     * with `^{}` and what it finally names, and for a repository with none, a line that names `capabilities^{}` only.
     */
    private suspend fun olderAdvertisement(packets: PacketReader, first: Packet) {
        version = 0
        wire.older()
        val names = ArrayList<Pair<String, ObjectId>>()
        val peeled = HashMap<String, ObjectId>()
        val symbolic = HashMap<String, String>()
        var packet = first
        var opening = true
        // Lines and offers are counted as read, so that one repeated forever reaches the limit.
        var listed = 0
        while (packet != Packet.Flush) {
            if (packet !is Packet.Data) damaged("The server's list of references is not in git's protocol")
            var text = packet.bytes.decodeToString().removeSuffix("\n")
            if (opening) {
                opening = false
                val nul = text.indexOf('\u0000')
                if (nul < 0) damaged("The server's list of references does not say what it can do")
                for ((said, offer) in text.substring(nul + 1).split(' ').filter(String::isNotEmpty).withIndex()) {
                    if (said == MOST_CAPABILITIES) tooLarge("The server says it can do more than $MOST_CAPABILITIES things")
                    val value = if ('=' in offer) offer.substringAfter('=') else null
                    if (offer.startsWith("symref=") && value != null && ':' in value) symbolic[value.substringBefore(':')] = value.substringAfter(':')
                    else capabilities[offer.substringBefore('=')] = value
                }
                text = text.substring(0, nul)
            }
            if (listed++ == limits.maxReferences) tooLarge("The server lists more than ${limits.maxReferences} references")
            val id = ObjectId.parseOrNull(text.substringBefore(' ')) ?: damaged("The server listed a reference with no object id")
            val name = text.substringAfter(' ', "")
            when {
                name == "capabilities^{}" -> {}
                name.endsWith("^{}") -> peeled[name.removeSuffix("^{}")] = id
                else -> names += name to id
            }
            packet = packets.line()
        }
        val format = capabilities["object-format"]
        if (format != null && format != "sha1") unsupported("The repository names its objects with $format, and kgit reads SHA-1")
        // A name git would not take, or a symbolic one leading to such a name, is passed over, as git does.
        listedFirst = names.mapNotNull { (name, id) ->
            val target = symbolic[name]?.takeIf(RefNames::isValid)
            if (name != "HEAD" && !RefNames.isValid(name)) null else RemoteReference(name, id, target, peeled[name])
        }
    }

    /**
     * Reads what a server that is to be pushed to lists first, in protocol version 0: its references, the first with what
     * it can do after a NUL, and for a repository with none, a line that names `capabilities^{}` only.
     */
    private suspend fun pushAdvertisement(input: Input) {
        val packets = PacketReader(input, "The server's first answer")
        var packet = packets.line()
        if (packet is Packet.Data && packet.text.startsWith("# service=")) {
            if (packets.line() != Packet.Flush) damaged("The server's first answer is not in git's protocol")
            packet = packets.line()
        }
        val references = ArrayList<RemoteReference>()
        val also = HashSet<ObjectId>()
        var first = true
        while (packet != Packet.Flush) {
            if (packet !is Packet.Data) damaged("The server's list of references is not in git's protocol")
            var text = packet.bytes.decodeToString().removeSuffix("\n")
            if (first) {
                first = false
                val nul = text.indexOf('\u0000')
                if (nul >= 0) {
                    for (offer in text.substring(nul + 1).split(' ').filter(String::isNotEmpty)) {
                        if (capabilities.size == MOST_CAPABILITIES) tooLarge("The server says it can do more than $MOST_CAPABILITIES things")
                        capabilities[offer.substringBefore('=')] = if ('=' in offer) offer.substringAfter('=') else null
                    }
                    text = text.substring(0, nul)
                }
            }
            if (references.size + also.size == limits.maxReferences) tooLarge("The server lists more than ${limits.maxReferences} references")
            val id = ObjectId.parseOrNull(text.substringBefore(' ')) ?: damaged("The server listed a reference with no object id")
            val name = text.substringAfter(' ', "")
            when {
                name == "capabilities^{}" -> {}
                name == ".have" -> also += id
                RefNames.isValid(name) -> references += RemoteReference(name, id, null, null)
            }
            packet = packets.line()
        }
        val format = capabilities["object-format"]
        if (format != null && format != "sha1") unsupported("The repository names its objects with $format, and kgit writes SHA-1")
        if ("report-status" !in capabilities) unsupported("The server does not say what it did with each reference pushed, which kgit needs to push")
        advertised = references
        alsoHas = also
    }

    /**
     * Sends [commands] to a server opened for a push, with what [pack] writes after them when it is given, and reads what
     * the server did with each reference: null for one it took, and its reason for one it refused. Where history stops
     * in a shallow repository, [shallow], is said first, as git says it. With [atomic], the server is asked to update
     * every reference or none, and [options] are sent after the commands as git's push options; the caller has checked
     * that the server offers each.
     *
     * @throws GitException [GitFailure.Refused] when the server could not take the pack it was sent, and
     *   [GitFailure.Damaged] when its answer is not one git gives.
     */
    suspend fun push(
        commands: List<PushCommand>,
        shallow: Collection<ObjectId>,
        pack: (suspend (ByteSink) -> Unit)?,
        atomic: Boolean = false,
        options: List<String> = emptyList(),
        certificate: Pair<PushCertificate, String>? = null,
    ): Map<String, String?> {
        check(service == Service.ReceivePack)
        // A signed push sends its commands inside a certificate signed with the server's nonce, as git builds one.
        val signed = certificate?.let { (cert, pushee) ->
            val nonce = capabilities["push-cert"] ?: unsupported("The server does not take signed pushes")
            val text = buildString {
                append("certificate version 0.1\n")
                // git names the pusher by the signing key's id and the time, and an HTTP address with a closing /.
                append("pusher ${cert.keyId} ${cert.pusher.line().substringAfter("> ")}\n")
                // Either names the server without the user, in SSH's short form too.
                val anonymous = if ("://" in pushee) pushee.replace(Regex("^([a-z][a-z0-9+.-]*://)[^/@]*@"), "$1") else pushee.substringAfter('@')
                append("pushee ${if (anonymous.startsWith("http") && !anonymous.endsWith("/")) "$anonymous/" else anonymous}\n")
                append("nonce $nonce\n")
                options.forEach { append("push-option $it\n") }
                append('\n')
                commands.forEach { append("${it.old ?: RefUpdates.ZERO} ${it.new ?: RefUpdates.ZERO} ${it.name}\n") }
            }
            text + cert.sign(text)
        }
        val banded = "side-band-64k" in capabilities
        val asking = buildList {
            add("report-status")
            if (banded) add("side-band-64k")
            if ("delete-refs" in capabilities) add("delete-refs")
            if ("quiet" in capabilities) add("quiet")
            if ("object-format" in capabilities) add("object-format=sha1")
            if (atomic) add("atomic")
            if (options.isNotEmpty()) add("push-options")
            add("agent=git/$AGENT")
        }.joinToString(" ")
        val head = PacketWriter().apply {
            shallow.forEach { line("shallow $it") }
            if (signed != null) {
                data(("push-cert\u0000" + asking).encodeToByteArray())
                signed.removeSuffix("\n").split('\n').forEach { line(it) }
                line("push-cert-end")
            } else {
                commands.forEachIndexed { i, command ->
                    val text = "${command.old ?: RefUpdates.ZERO} ${command.new ?: RefUpdates.ZERO} ${command.name}"
                    if (i == 0) data((text + "\u0000" + asking).encodeToByteArray()) else line(text)
                }
            }
            flush()
            // Push options follow the commands, one to a line, and end with their own flush, as git sends them.
            if (options.isNotEmpty()) {
                options.forEach { line(it) }
                flush()
            }
        }.bytes()
        awaited = false
        return wire.ask(head, pack) { input ->
            val band = if (banded) SideBand(PacketReader(input, "The server's answer")) else null
            val report = band?.let { Input(it) } ?: input
            val packets = PacketReader(report, "The server's report of the push")
            val unpacked = packets.line()
            if (unpacked !is Packet.Data || !unpacked.text.startsWith("unpack ")) damaged("The server's report of the push is not in git's protocol")
            if (unpacked.text != "unpack ok") refused("The server could not take what was sent: ${unpacked.text.removePrefix("unpack ").take(PacketReader.MOST_SHOWN)}")
            val outcomes = LinkedHashMap<String, String?>()
            while (true) {
                val packet = packets.line()
                if (packet == Packet.Flush) break
                if (packet !is Packet.Data) damaged("The server's report of the push is not in git's protocol")
                val text = packet.text
                when {
                    text.startsWith("ok ") -> outcomes[text.removePrefix("ok ")] = null
                    text.startsWith("ng ") -> text.removePrefix("ng ").let { outcomes[it.substringBefore(' ')] = it.substringAfter(' ', "refused").take(PacketReader.MOST_SHOWN) }
                    // Notes report-status-v2 adds about a reference, which kgit does not ask for.
                    text.startsWith("option ") -> {}
                    else -> damaged("The server's report of the push is not in git's protocol")
                }
                if (outcomes.size > commands.size) damaged("The server reports on more references than were pushed")
            }
            for (command in commands) if (command.name !in outcomes) damaged("The server's report of the push leaves out ${command.name}")
            // The server runs its own hooks after it reports, and may stop them if no one is listening, so git waits, and
            // so does this. The push is done: what goes wrong from here is not its failure.
            bestEffort {
                val rest = ByteArray(1024)
                do {
                    val read = band?.read(rest, 0, rest.size) ?: if (input.atEnd()) -1 else input.available.also(input::take)
                } while (read >= 0)
            }
            currentCoroutineContext().ensureActive()
            outcomes
        }
    }

    companion object {
        const val AGENT = "kgit"
        private const val MOST_CAPABILITIES = 1000

        /** Opens a conversation with the repository at [address] for [service], and runs [use] with it. */
        suspend fun <T> with(network: GitNetwork, address: String, limits: GitLimits, service: Service = Service.UploadPack, use: suspend (Connection) -> T): T {
            checkAddress(address)
            val wire = if (SshAddress.isOne(address)) SshWire.open(network, SshAddress.parse(address), service) else HttpWire(network, address, service)
            var awaited = false
            try {
                val connection = Connection(wire, limits, service)
                connection.open()
                val value = use(connection)
                awaited = connection.awaited
                return value
            } finally {
                withContext(NonCancellable) { bestEffort { wire.close(awaited) } }
            }
        }

        /**
         * Refuses an address kgit will not connect to: anything but SSH, and HTTPS, or HTTP to this machine, and any with
         * a password in it, which would be written where the address is kept.
         */
        fun checkAddress(address: String) {
            if (SshAddress.isOne(address)) SshAddress.parse(address) else checkWebAddress(address)
        }

        /** [checkAddress] where only HTTPS will do, or HTTP to this machine, as where a server's redirect leads. */
        fun checkWebAddress(address: String) {
            val url = try {
                Url(address)
            } catch (e: Exception) {
                unsupported("\"${address.take(PacketReader.MOST_SHOWN)}\" is not an address kgit can fetch from")
            }
            if (url.password != null) unsupported("${shown(address)} has a password in it: give credentials through GitNetwork instead")
            when (url.protocol) {
                URLProtocol.HTTPS -> {}
                URLProtocol.HTTP -> if (!isThisMachine(url.host)) unsupported("kgit connects to other machines over HTTPS or SSH only, and ${shown(address)} is plain HTTP")
                else -> unsupported("kgit fetches over HTTPS or SSH, and not ${url.protocol.name}")
            }
        }

        private fun isThisMachine(host: String): Boolean {
            val name = host.lowercase().removePrefix("[").removeSuffix("]")
            return name == "localhost" || name.endsWith(".localhost") || name == "::1" || name.startsWith("127.")
        }

        /** [address] without the user name, if it has one and is not SSH's, as it may appear in an error. */
        fun shown(address: String): String = if (SshAddress.isOne(address)) SshAddress.shown(address) else try {
            val url = Url(address)
            if (url.user == null) address else URLBuilder(url).apply { user = null; password = null }.buildString()
        } catch (_: Exception) {
            "the address given"
        }

    }
}

/** Whether this runs in a browser, where a page's requests are limited to sites that allow them. */
internal expect val inBrowser: Boolean
