package com.fireprogram.speakloop.server.cli

import com.fireprogram.speakloop.server.DeterministicIdGenerator
import com.fireprogram.speakloop.server.MutableEpochClock
import com.fireprogram.speakloop.server.budget.BudgetService
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.provider.ProviderOperation
import com.fireprogram.speakloop.server.session.ProviderDispatchLedger
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import org.junit.jupiter.api.Assumptions.assumeTrue
import com.fireprogram.speakloop.server.persistence.SqliteOpenMode
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiabilityCliTest {
    @TempDir lateinit var temp: Path
    private fun setup(name:String="ops.db"): Pair<Path, ProviderDispatchLedger> {
        val path = temp.resolve(name).toAbsolutePath(); val clock = MutableEpochClock()
        val db = SqliteDatabase(path); val budget = BudgetService(db, clock, DeterministicIdGenerator(), 20_000, 0)
        budget.reserve("s", 10, 1); val ledger = ProviderDispatchLedger(db, clock, budget)
        assertTrue(ledger.beginLiability("s", "t", "p", ProviderOperation.DIALOGUE, 10)); clock.epochMs += 2
        return path to ledger
    }
    @Test fun `Windows native file id is available for existing database`() {
        val (path,_)=setup("native-id.db")
        if(System.getProperty("os.name").startsWith("Windows",true)) assertTrue(SystemWindowsFileIdProvider.query(path)!=null)
    }
    @Test fun `localized native file id parser accepts one token and rejects ambiguity`() {
        val id="00000000000000000004000000025f53"
        assertEquals(id,SystemWindowsFileIdProvider.parseOutput("本地化 ID 是 0x$id\r\n".toByteArray(Charsets.UTF_8)))
        assertEquals(null,SystemWindowsFileIdProvider.parseOutput("0x$id x 0x$id".toByteArray()))
        assertEquals(null,SystemWindowsFileIdProvider.parseOutput("0x$id\u0000".toByteArray()))
    }
    @Test fun `inspect is bounded content free and CLI rejects secrets before provider setup`() {
        val (path, _) = setup(); val out = ByteArrayOutputStream()
        assertEquals(0, LiabilityCli.run(arrayOf("liability", "inspect"), mapOf("APP_DATABASE_PATH" to path.toString()), ByteArrayInputStream("{\"version\":1,\"limit\":100}".toByteArray()), PrintStream(out)))
        val text = out.toString(); assertTrue(text.contains("sessionId")); assertTrue(!text.contains("transcript") && !text.contains("PCM"))
        assertEquals(64, LiabilityCli.run(arrayOf("liability", "inspect"), mapOf("APP_DATABASE_PATH" to path.toString(), "ALIBABA_API_KEY" to "x")))
    }
    @Test fun `reconcile accepts exact replay and refuses malformed input`() {
        val (path, _) = setup(); val json = """{"version":1,"sessionId":"s","requestId":"t","action":"CONFIRMED_BILLED","approvalId":"approval-operator-1","confirmation":"CONFIRMED_BILLED s t"}"""
        fun call(body:String):Int = LiabilityCli.run(arrayOf("liability","reconcile"), mapOf("APP_DATABASE_PATH" to path.toString()), ByteArrayInputStream(body.toByteArray()), PrintStream(ByteArrayOutputStream()))
        assertEquals(0, call(json)); assertEquals(0, call(json)); assertEquals(64, call("{}")); assertEquals(66, LiabilityCli.run(arrayOf("liability","inspect"), emptyMap()))
    }
    @Test fun `strict input path and lock guards fail closed`() {
        val (path, _) = setup()
        fun inspect(body: ByteArray) = LiabilityCli.run(arrayOf("liability","inspect"), mapOf("APP_DATABASE_PATH" to path.toString()), ByteArrayInputStream(body), PrintStream(ByteArrayOutputStream()))
        assertEquals(64, inspect("{\"version\":1,\"limit\":0}".toByteArray()))
        assertEquals(64, inspect("{\"version\":1,\"limit\":501}".toByteArray()))
        assertEquals(64, inspect(byteArrayOf(0xff.toByte())))
        assertEquals(64, inspect(ByteArray(4097){'x'.code.toByte()}))
        assertEquals(64, inspect("{\"version\":1,\"limit\":1,\"limit\":1}".toByteArray()))
        DbProcessLock(DatabaseIdentity.of(path)).use { assertEquals(75, inspect("{\"version\":1,\"limit\":1}".toByteArray())) }
        assertEquals(0, inspect("{\"version\":1,\"limit\":1}".toByteArray()))
        val missing=temp.resolve("missing.db").toAbsolutePath(); assertEquals(66, LiabilityCli.run(arrayOf("liability","inspect"),mapOf("APP_DATABASE_PATH" to missing.toString()),ByteArrayInputStream(ByteArray(0)),PrintStream(ByteArrayOutputStream()))); assertTrue(!Files.exists(missing))
    }
    @Test fun `inspect pagination is stable escaped and field allowlisted`() {
        val (path, _) = setup(); val db=SqliteDatabase(path)
        db.immediateTransaction { c -> (1..4).forEach { n -> c.prepareStatement("INSERT INTO provider_cost_liabilities(session_id,request_id,provider_id,operation,fixed_fen,month_key,state,created_at_ms,updated_at_ms) VALUES(?,?,?,?,1,'2026-01','UNCERTAIN',?,?)").use { s -> s.setString(1,"s$n");s.setString(2,"r$n");s.setString(3,"p-$n");s.setString(4,"DIALOGUE");s.setLong(5,n.toLong());s.setLong(6,n.toLong());s.executeUpdate() } } }
        fun page(after:String?=null):String { val input="{\"version\":1,\"limit\":2${after?.let { ",\"after\":$it" } ?: ""}}"; val out=ByteArrayOutputStream(); assertEquals(0,LiabilityCli.run(arrayOf("liability","inspect"),mapOf("APP_DATABASE_PATH" to path.toString()),ByteArrayInputStream(input.toByteArray()),PrintStream(out)));return out.toString() }
        val all=mutableListOf<String>(); var cursor:String?=null; repeat(3){ val obj=Json.parseToJsonElement(page(cursor)).jsonObject; val items=obj["items"]!!.jsonArray; items.forEach { all+=it.jsonObject["requestId"]!!.toString() }; items.forEach { assertEquals(setOf("sessionId","requestId","providerId","operation","fixedFen","monthKey","state","updatedAt","eligibility"),it.jsonObject.keys) }; cursor=obj["nextCursor"]?.takeIf { it.toString()!="null" }?.toString() }
        assertEquals(5,all.size);assertEquals(5,all.toSet().size);assertTrue(all.none { it.contains("transcript")||it.contains("PCM")||it.contains("approval") })
    }
    @Test fun `cli paths schema and strict syntax leave invalid targets untouched`() {
        val bad=temp.resolve("bad.db").toAbsolutePath(); Files.writeString(bad,"not sqlite",StandardOpenOption.CREATE); val before=Files.readAllBytes(bad)
        fun run(path:Path, body:String="{\"version\":1,\"limit\":1}")=LiabilityCli.run(arrayOf("liability","inspect"),mapOf("APP_DATABASE_PATH" to path.toString()),ByteArrayInputStream(body.toByteArray()),PrintStream(ByteArrayOutputStream()))
        assertEquals(74,run(bad));assertTrue(Files.readAllBytes(bad).contentEquals(before));assertTrue(!Files.exists(bad.resolveSibling("bad.db.lock")))
        val (path,_)=setup(); listOf("{\"version\":1,\"limit\":1,\"x\":1}","{\"version\":1}","{\"version\":null,\"limit\":1}","{\"version\":\"1\",\"limit\":1}","{\"version\":1,\"limit\":1} trailing","{\"version\":1,\"limit\":1,\"\\u006cimit\":1}").forEach { assertEquals(64,run(path,it)) }
    }
    @Test fun `CLI reconciliation actions are month pinned audited idempotent and refuse final targets`() {
        val (path, _) = setup(); val billed="""{"version":1,"sessionId":"s","requestId":"t","action":"CONFIRMED_BILLED","approvalId":"approval-operator-1","confirmation":"CONFIRMED_BILLED s t"}"""
        fun call(body:String)=LiabilityCli.run(arrayOf("liability","reconcile"),mapOf("APP_DATABASE_PATH" to path.toString()),ByteArrayInputStream(body.toByteArray()),PrintStream(ByteArrayOutputStream()))
        assertEquals(0,call(billed));assertEquals(0,call(billed));
        val conflict=billed.replace("CONFIRMED_BILLED","CONFIRMED_NOT_BILLED");assertEquals(69,call(conflict))
        val db=SqliteDatabase(path);assertEquals(10,db.read{c->c.createStatement().use{s->s.executeQuery("SELECT committed_fen FROM monthly_budgets").use{r->r.next();r.getLong(1)}}});assertEquals(1,db.read{c->c.createStatement().use{s->s.executeQuery("SELECT COUNT(*) FROM provider_liability_reconciliations").use{r->r.next();r.getInt(1)}}})
    }
    @Test fun `ledger reconciliation concurrent identical approval commits exactly once`() {
        val (path, ledger)=setup(); val pool=Executors.newFixedThreadPool(2);try{val outcomes=pool.invokeAll(List(2){Callable{ledger.reconcileOutcome("s","t","approval-operator-1",com.fireprogram.speakloop.server.session.LiabilityReconciliationAction.CONFIRMED_BILLED)}}).map{it.get()};assertEquals(1,outcomes.count{it.name=="APPLIED"});assertEquals(1,outcomes.count{it.name=="ALREADY_APPLIED"});assertEquals(10,SqliteDatabase(path).read{c->c.createStatement().use{s->s.executeQuery("SELECT committed_fen FROM monthly_budgets").use{r->r.next();r.getLong(1)}}})}finally{pool.shutdownNow()}
    }
    @Test fun `reconcile not billed active expired final and missing outcomes are durable`() {
        fun body(action:String,id:String="t",approval:String="approval-operator-1")="""{"version":1,"sessionId":"s","requestId":"$id","action":"$action","approvalId":"$approval","confirmation":"$action s $id"}"""
        run { val (path, _) = setup()
            fun call(x:String):Int = LiabilityCli.run(arrayOf("liability","reconcile"),mapOf("APP_DATABASE_PATH" to path.toString()),ByteArrayInputStream(x.toByteArray()),PrintStream(ByteArrayOutputStream()))
            assertEquals(0,call(body("CONFIRMED_NOT_BILLED"))); val db=SqliteDatabase(path)
            val state=db.read { c -> c.createStatement().use { s -> s.executeQuery("SELECT state FROM provider_cost_liabilities").use { r -> r.next();r.getString(1) } } }; assertEquals("RELEASED",state)
            val committed=db.read { c -> c.createStatement().use { s -> s.executeQuery("SELECT committed_fen FROM monthly_budgets").use { r -> r.next();r.getLong(1) } } };assertEquals(0,committed) }
        run { val path=temp.resolve("active.db").toAbsolutePath();val clock=MutableEpochClock(System.currentTimeMillis());val db=SqliteDatabase(path);val budget=BudgetService(db,clock,DeterministicIdGenerator(),20_000,0);budget.reserve("s",10,60_000);val l=ProviderDispatchLedger(db,clock,budget);assertTrue(l.beginLiability("s","t","p",ProviderOperation.DIALOGUE,10));val code=LiabilityCli.run(arrayOf("liability","reconcile"),mapOf("APP_DATABASE_PATH" to path.toString()),ByteArrayInputStream(body("CONFIRMED_BILLED").toByteArray()),PrintStream(ByteArrayOutputStream()));assertEquals(69,code);assertEquals("IN_FLIGHT",db.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities").use{r->r.next();r.getString(1)}}}) }
        run { val(path,l)=setup("final.db");l.settleLiability("s","t","p",ProviderOperation.DIALOGUE); val code=LiabilityCli.run(arrayOf("liability","reconcile"),mapOf("APP_DATABASE_PATH" to path.toString()),ByteArrayInputStream(body("CONFIRMED_NOT_BILLED").toByteArray()),PrintStream(ByteArrayOutputStream()));assertEquals(69,code) }
    }
    @Test fun `CLI liability branch ignores invalid provider config but secret refuses before DB`() {
        val path=temp.resolve("no-create.db").toAbsolutePath()
        assertEquals(64,LiabilityCli.run(arrayOf("liability","inspect"),mapOf("APP_DATABASE_PATH" to path.toString(),"ALIBABA_API_KEY" to "x","APP_PROVIDER" to "bad"),ByteArrayInputStream(ByteArray(0)),PrintStream(ByteArrayOutputStream())));assertTrue(!Files.exists(path))
        val(existing,_)=setup();assertEquals(0,LiabilityCli.run(arrayOf("liability","inspect"),mapOf("APP_DATABASE_PATH" to existing.toString(),"APP_PROVIDER" to "bad"),ByteArrayInputStream("{\"version\":1,\"limit\":1}".toByteArray()),PrintStream(ByteArrayOutputStream())))
    }
    @Test fun `hardlink aliases share identity lock and replacement is detected`() {
        val (path,_)=setup("identity.db"); val alias=temp.resolve("identity-alias.db")
        val linked=runCatching { Files.createLink(alias,path);true }.getOrDefault(false); assumeTrue(linked,"hardlinks unavailable")
        val a=DatabaseIdentity.of(path);val b=DatabaseIdentity.of(alias);assertEquals(a.lockPath(),b.lockPath())
        DbProcessLock(a).use { assertTrue(runCatching { DbProcessLock(b) }.isFailure) }
        val replacement=temp.resolve("replacement.db"); Files.copy(path,replacement); Files.move(replacement,path,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertTrue(!a.stillMatches())
    }
    @Test fun `existing database rechecks identity after driver opens before user SQL`() {
        val (path,_)=setup("recheck.db"); val identity=DatabaseIdentity.of(path); val replacement=temp.resolve("recheck-b.db");Files.copy(path,replacement);var opens=0;var userSql=false
        val db=SqliteDatabase(path,openMode=SqliteOpenMode.REQUIRE_EXISTING_READ_ONLY,expectedIdentity=identity,afterDriverOpen={ opens++;if(opens==2)Files.move(replacement,path,java.nio.file.StandardCopyOption.REPLACE_EXISTING) })
        assertEquals(1,opens)
        assertTrue(runCatching { db.read { userSql=true } }.isFailure);assertTrue(!userSql);assertEquals(2,opens)
        assertTrue(Files.deleteIfExists(path))
    }
    @Test fun `CLI inspect supports actual special-character database path`() {
        val original=temp.resolve("special-source.db").toAbsolutePath();SqliteDatabase(original)
        val special=temp.resolve("ops # .db").toAbsolutePath();Files.move(original,special)
        val out=ByteArrayOutputStream();assertEquals(0,LiabilityCli.run(arrayOf("liability","inspect"),mapOf("APP_DATABASE_PATH" to special.toString()),ByteArrayInputStream("{\"version\":1,\"limit\":1}".toByteArray()),PrintStream(out)))
    }
}
