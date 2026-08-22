package com.fireprogram.speakloop.server.cli

import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.persistence.SqliteOpenMode
import com.fireprogram.speakloop.server.session.LiabilityReconciliationAction
import com.fireprogram.speakloop.server.session.ProviderDispatchLedger
import com.fireprogram.speakloop.server.util.SystemEpochClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.InputStream
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit

/** Deliberately narrow, provider-free finance break-glass interface. */
object LiabilityCli {
    private val id = Regex("[A-Za-z0-9_-]{1,96}")
    private val approval = Regex("[A-Za-z0-9][A-Za-z0-9._-]{7,127}")
    fun run(args: Array<String>, environment: Map<String, String> = System.getenv(), input: InputStream = System.`in`, output: PrintStream = System.out): Int {
        if (args.size != 2 || args[0] != "liability" || args[1] !in setOf("inspect", "reconcile")) return 64
        if (listOf("ALIBABA_API_KEY", "TENCENT_SECRET_KEY", "TENCENT_SECRET_ID").any { environment.containsKey(it) }) return 64
        val path = environment["APP_DATABASE_PATH"]?.let(Path::of) ?: return 66
        if (!path.isAbsolute || Files.isSymbolicLink(path)) return 66
        return try {
            DatabaseBootstrapLock(path).use {
            // Validate before creating the adjacent lock file: an unknown database must
            // be observationally read-only to this operational command.
            if (!Files.isRegularFile(path)) return 66
            val identity=runCatching { DatabaseIdentity.of(path) }.getOrElse { return 66 }
            SqliteDatabase(identity.realPath, openMode = SqliteOpenMode.REQUIRE_EXISTING_READ_ONLY, expectedIdentity = identity)
            DbProcessLock(identity).use {
                if (!identity.stillMatches()) return 66
                val db = SqliteDatabase(identity.realPath, openMode = SqliteOpenMode.REQUIRE_EXISTING_READ_WRITE, expectedIdentity = identity)
                if (!identity.stillMatches()) return 66
                if (args[1] == "inspect") inspect(db, input, output) else reconcile(db, input, output)
            }
            }
        } catch (_: LockBusy) { 75 } catch (e: java.sql.SQLException) { if (e.errorCode in setOf(5,6)) 75 else 74 } catch (_: IllegalArgumentException) { 64 } catch (_: IllegalStateException) { 74 } catch (_: Throwable) { 70 }
    }
    private fun inspect(db: SqliteDatabase, input: InputStream, out: PrintStream): Int {
        val obj = strictObject(input, setOf("version", "limit", "after"), setOf("version", "limit"))
        val limitPrimitive = obj["limit"]?.jsonPrimitive ?: throw IllegalArgumentException(); if (quoted(limitPrimitive)) throw IllegalArgumentException()
        val versionPrimitive = obj["version"]?.jsonPrimitive ?: throw IllegalArgumentException(); if (quoted(versionPrimitive)) throw IllegalArgumentException()
        val limit = limitPrimitive.content.toIntOrNull() ?: throw IllegalArgumentException()
        if (versionPrimitive.content.toIntOrNull() != 1 || limit !in 1..500) throw IllegalArgumentException()
        val after = obj["after"]?.jsonObject
        if (after != null && after.keys != setOf("updatedAt","sessionId","requestId")) throw IllegalArgumentException()
        if (after != null && (after["updatedAt"]?.jsonPrimitive?.let(::quoted) != false || after["sessionId"]?.jsonPrimitive?.let(::quoted) != true || after["requestId"]?.jsonPrimitive?.let(::quoted) != true)) throw IllegalArgumentException()
        val afterAt = after?.get("updatedAt")?.jsonPrimitive?.content?.toLongOrNull() ?: Long.MIN_VALUE
        val afterSession = after?.get("sessionId")?.jsonPrimitive?.content ?: ""
        val afterRequest = after?.get("requestId")?.jsonPrimitive?.content ?: ""
        if (after != null && (afterAt < 0 || !id.matches(afterSession) || !id.matches(afterRequest))) throw IllegalArgumentException()
        val now = SystemEpochClock.nowEpochMs()
        val rows = db.read { c -> c.prepareStatement("""SELECT l.session_id,l.request_id,l.provider_id,l.operation,l.fixed_fen,l.month_key,l.state,l.updated_at_ms,
            EXISTS(SELECT 1 FROM budget_reservations r WHERE r.session_id=l.session_id AND r.status='RESERVED' AND r.expires_at_ms>?),
            EXISTS(SELECT 1 FROM budget_reservations r WHERE r.session_id=l.session_id AND r.status='RESERVED' AND r.expires_at_ms<=?)
            FROM provider_cost_liabilities l WHERE l.state IN ('IN_FLIGHT','RESPONDED','UNCERTAIN') AND NOT EXISTS(SELECT 1 FROM turn_charges t WHERE t.session_id=l.session_id AND t.turn_id=l.request_id)
            AND (l.updated_at_ms>? OR (l.updated_at_ms=? AND (l.session_id>? OR (l.session_id=? AND l.request_id>?)))) ORDER BY l.updated_at_ms,l.session_id,l.request_id LIMIT ?""").use { s ->
            s.setLong(1,now);s.setLong(2,now);s.setLong(3,afterAt);s.setLong(4,afterAt);s.setString(5,afterSession);s.setString(6,afterSession);s.setString(7,afterRequest);s.setInt(8,limit+1)
            s.executeQuery().use { r -> buildList { while(r.next()) add(InspectRow(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getString(6),r.getString(7),r.getLong(8),if(r.getInt(9)!=0) "ACTIVE_RESERVATION" else if(r.getInt(10)!=0) "EXPIRED_RESERVATION" else "ELIGIBLE")) } }
        } }
        rows.forEach { row -> check(id.matches(row.session) && id.matches(row.request) && row.provider.matches(Regex("[A-Za-z0-9_.-]{1,96}")) && row.operation in setOf("DIALOGUE","SCRIPTED_ASSESSMENT","WEEKLY_READING","WEEKLY_FREE_SPEECH") && row.fixed in 1..20_000 && row.month.matches(Regex("\\d{4}-\\d{2}")) && row.state in setOf("IN_FLIGHT","RESPONDED","UNCERTAIN") && row.updated >= 0) { "invalid liability row" } }
        val page=rows.take(limit); val next=rows.getOrNull(limit)?.let { page.last() }
        val response = buildJsonObject { putJsonArray("items") { page.forEach { row -> add(buildJsonObject { put("sessionId",row.session);put("requestId",row.request);put("providerId",row.provider);put("operation",row.operation);put("fixedFen",row.fixed);put("monthKey",row.month);put("state",row.state);put("updatedAt",row.updated);put("eligibility",row.eligibility) }) } }; put("nextCursor", next?.let { buildJsonObject { put("updatedAt",it.updated);put("sessionId",it.session);put("requestId",it.request) } } ?: JsonNull) }
        out.println(Json.encodeToString(JsonObject.serializer(), response)); return 0
    }
    private fun reconcile(db: SqliteDatabase, input: InputStream, out: PrintStream): Int {
        val required = setOf("version","sessionId","requestId","action","approvalId","confirmation")
        val obj = strictObject(input, required, required)
        if (obj["version"]?.jsonPrimitive?.let { !quoted(it) && it.content == "1" } != true) return 64
        if (listOf("sessionId","requestId","action","approvalId","confirmation").any { obj[it]?.jsonPrimitive?.let(::quoted) != true }) return 64
        val session = obj["sessionId"]!!.jsonPrimitive.content; val request = obj["requestId"]!!.jsonPrimitive.content
        val action = runCatching { LiabilityReconciliationAction.valueOf(obj["action"]!!.jsonPrimitive.content) }.getOrElse { return 64 }
        val approvalId = obj["approvalId"]!!.jsonPrimitive.content
        if (!id.matches(session) || !id.matches(request) || !approval.matches(approvalId) || obj["confirmation"]!!.jsonPrimitive.content != "${action.name} $session $request") return 64
        val outcome = ProviderDispatchLedger(db, SystemEpochClock).reconcileOutcome(session, request, approvalId, action)
        out.println(Json.encodeToString(JsonObject.serializer(), buildJsonObject { put("status", outcome.name) }))
        return if (outcome.name.startsWith("REFUSED")) 69 else 0
    }
    private fun strictObject(input: InputStream, allowed:Set<String>, required:Set<String>): JsonObject {
        val bytes=input.readNBytes(4097); try {
            if(bytes.size>4096) throw IllegalArgumentException()
            val raw=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            // Json itself permits duplicate names; a top-level lexical scan rejects every
            // duplicate before semantic parsing (escaped spellings decode through Json).
            val keys=Regex("\\\"((?:\\\\.|[^\\\"])*)\\\"\\s*:").findAll(raw).map { Json.parseToJsonElement("\"${it.groupValues[1]}\"").jsonPrimitive.content }.toList()
            if(keys.size != keys.toSet().size) throw IllegalArgumentException()
            val obj=Json.parseToJsonElement(raw).jsonObject
            if(obj.keys.any { it !in allowed } || !obj.keys.containsAll(required)) throw IllegalArgumentException()
            return obj
        } catch (_: java.nio.charset.CharacterCodingException) { throw IllegalArgumentException()
        } catch (_: kotlinx.serialization.SerializationException) { throw IllegalArgumentException()
        } finally { bytes.fill(0) }
    }
    private data class InspectRow(val session:String,val request:String,val provider:String,val operation:String,val fixed:Long,val month:String,val state:String,val updated:Long,val eligibility:String)
    private fun quoted(value: JsonPrimitive): Boolean = value.toString().startsWith('"')
}
private class LockBusy : RuntimeException()
/** Narrow seam: tests never execute fsutil and production never parses an unchecked command result. */
fun interface WindowsFileIdProvider { fun query(realPath:Path):String? }
internal object SystemWindowsFileIdProvider:WindowsFileIdProvider {
    override fun query(realPath:Path):String? = runCatching {
        val root=System.getenv("SystemRoot") ?: System.getenv("WINDIR") ?: return null
        val executable=Path.of(root,"System32","fsutil.exe")
        if(!Files.isRegularFile(executable)||Files.isSymbolicLink(executable))return null
        val builder=ProcessBuilder(executable.toString(),"file","queryFileID",realPath.toString())
        builder.environment().keys.removeAll(setOf("ALIBABA_API_KEY","TENCENT_SECRET_KEY","TENCENT_SECRET_ID"))
        val process=builder.start()
        // Drain independently so a hostile/erroring child cannot block on either pipe.
        val outFuture=java.util.concurrent.CompletableFuture.supplyAsync { process.inputStream.readNBytes(8193) }
        val errFuture=java.util.concurrent.CompletableFuture.supplyAsync { process.errorStream.readNBytes(8193) }
        if(!process.waitFor(1500,TimeUnit.MILLISECONDS)){process.destroyForcibly();process.waitFor(500,TimeUnit.MILLISECONDS);return null}
        val out=outFuture.get(500,TimeUnit.MILLISECONDS); val err=errFuture.get(500,TimeUnit.MILLISECONDS)
        if(process.exitValue()!=0||out.size>8192||err.size>8192||err.isNotEmpty())return null
        parseOutput(out)
    }.getOrNull()
    /** fsutil is localized; accept one bounded ASCII File-ID token, never a translated sentence. */
    internal fun parseOutput(raw:ByteArray):String? {
        if(raw.any { it.toInt() in 0..8 || it.toInt() in 11..12 || it.toInt() in 14..31 || it==0.toByte() }) return null
        val text=raw.toString(Charsets.ISO_8859_1); val tokens=Regex("0x([0-9A-Fa-f]{32})").findAll(text).toList()
        if(tokens.size!=1 || text.indexOf("0x")!=tokens.single().range.first) return null
        return tokens.single().groupValues[1].lowercase().takeIf { it.any { c->c!='0' } }
    }
}
class DatabaseIdentity private constructor(
    val realPath:Path,
    private val stableKey:String,
    private val nativeProvider:WindowsFileIdProvider,
    private val windowsFallback:Boolean,
) {
    /** A pathname is never an identity fallback: replacement and aliases must fail closed. */
    fun stillMatches():Boolean = runCatching { stableKeyFor(realPath,nativeProvider,windowsFallback)==stableKey }.getOrDefault(false)
    companion object {
        fun of(path:Path, nativeProvider:WindowsFileIdProvider=SystemWindowsFileIdProvider, forceWindows:Boolean=System.getProperty("os.name").startsWith("Windows",true)):DatabaseIdentity {
            require(!Files.isSymbolicLink(path)); val real=path.toRealPath(LinkOption.NOFOLLOW_LINKS)
            return DatabaseIdentity(real,stableKeyFor(real,nativeProvider,forceWindows),nativeProvider,forceWindows)
        }
        private fun stableKeyFor(real:Path, provider:WindowsFileIdProvider, windows:Boolean):String {
            val attrs=Files.readAttributes(real,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
            attrs.fileKey()?.toString()?.let { return "nio:$it" }
            require(windows) { "filesystem fileKey unavailable" }
            // Do not use drive letters, labels, or paths: junctions and mount aliases
            // can change those names. Windows exposes the volume serial through this
            // FileStore attribute; lack of it is a deliberate fail-closed condition.
            val volume=runCatching { Files.getFileStore(real).getAttribute("volume:vsn") }.getOrNull()?.let { value ->
                when(value) { is Number -> java.lang.Long.toUnsignedString(value.toLong(),16); else -> value.toString().lowercase() }
            }?.removePrefix("0x")?.takeIf { Regex("[0-9a-f]{1,16}").matches(it) } ?: throw IllegalArgumentException("windows volume serial unavailable")
            val id=provider.query(real) ?: throw IllegalArgumentException("windows file id unavailable")
            require(Regex("[0-9a-f]{32}").matches(id)) { "invalid windows file id" }
            return "win:$volume:$id"
        }
    }
    fun lockPath():Path { val hex=MessageDigest.getInstance("SHA-256").digest(stableKey.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)};return Path.of(System.getProperty("java.io.tmpdir"),"speakloop-db-$hex.lock") }
}
class DbProcessLock(identity: DatabaseIdentity) : AutoCloseable {
    private val channel: FileChannel
    private val lock: FileLock
    init { val lockPath=identity.lockPath(); if(Files.isSymbolicLink(lockPath)) throw IllegalArgumentException(); channel=FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE); lock=try { channel.tryLock() ?: throw LockBusy() } catch (t:Throwable) { channel.close(); if(t is LockBusy) throw t; throw LockBusy() } }
    override fun close() { lock.release(); channel.close() }
}
/**
 * Path-derived lock used only before a database has a stable file identity.  The
 * holder must hand off to [DbProcessLock] before releasing this lock.
 */
internal class DatabaseBootstrapLock(target:Path, createParent:Boolean=false):AutoCloseable {
    private val channel:FileChannel; private val lock:FileLock
    init {
        val requestedParent=target.toAbsolutePath().normalize().parent ?: throw IllegalArgumentException("database parent missing")
        if(createParent) Files.createDirectories(requestedParent)
        val parent=requestedParent.toRealPath()
        val key=MessageDigest.getInstance("SHA-256").digest((parent.toString()+"\u0000"+target.fileName).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
        val lockPath=Path.of(System.getProperty("java.io.tmpdir"),"speakloop-bootstrap-$key.lock")
        require(!Files.isSymbolicLink(lockPath)); channel=FileChannel.open(lockPath,StandardOpenOption.CREATE,StandardOpenOption.WRITE)
        lock=try { channel.tryLock() ?: throw LockBusy() } catch(t:Throwable) { runCatching { channel.close() };if(t is LockBusy)throw t;throw LockBusy() }
    }
    override fun close(){runCatching{lock.release()};channel.close()}
}
