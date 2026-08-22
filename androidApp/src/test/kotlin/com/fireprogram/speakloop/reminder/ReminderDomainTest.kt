package com.fireprogram.speakloop.reminder

import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

class ReminderDomainTest {
    private class MemoryStore(var value: ReminderConfig = ReminderConfig.disabled()) : ReminderStore { override fun read()=value; override fun write(config:ReminderConfig){value=config}; override fun clear(){value=ReminderConfig.disabled()} }
    private class Alarms : ReminderAlarmPort { val cancelled=mutableListOf<Int>(); val scheduled=mutableMapOf<Int,Instant>(); override fun cancel(requestCode:Int){cancelled+=requestCode;scheduled.remove(requestCode)}; override fun schedule(requestCode:Int,at:Instant){scheduled[requestCode]=at} }
    private val now=Instant.parse("2026-08-21T01:00:00Z")
    @Test fun `default and corrupt configuration fail closed`() { val store=MemoryStore(ReminderConfig(true,0,900)); val alarms=Alarms(); ReminderScheduler(store,alarms,{now},{ZoneId.of("Asia/Shanghai")}).restoreOrCancel(); assertTrue(alarms.scheduled.isEmpty()); assertEquals((1..7).toList(),alarms.cancelled); assertFalse(store.read().isValidEnabled()) }
    @Test fun `schedules selected weekdays at next local time`() { val store=MemoryStore(); val alarms=Alarms(); val s=ReminderScheduler(store,alarms,{now},{ZoneId.of("Asia/Shanghai")}); s.saveAndReschedule(ReminderConfig(true,DayOfWeek.MONDAY.reminderBit() or DayOfWeek.FRIDAY.reminderBit(),9*60)); assertEquals(setOf(1,5),alarms.scheduled.keys); assertTrue(alarms.scheduled.values.all { it.isAfter(now) }) }
    @Test fun `timezone and DST planner returns a future instant`() { val beforeGap=Instant.parse("2026-03-08T06:00:00Z"); val next=ReminderPlanner.next(DayOfWeek.SUNDAY,2*60+30,beforeGap,ZoneId.of("America/New_York")); assertTrue(next.isAfter(beforeGap)); assertEquals(DayOfWeek.SUNDAY,next.atZone(ZoneId.of("America/New_York")).dayOfWeek) }
    @Test fun `enable and disable cancels before scheduling`() { val store=MemoryStore(); val alarms=Alarms(); val s=ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")}); s.saveAndReschedule(ReminderConfig(true,DayOfWeek.FRIDAY.reminderBit(),120)); assertEquals(7,alarms.cancelled.size); assertEquals(1,alarms.scheduled.size); s.disable(); assertTrue(alarms.scheduled.isEmpty()); assertFalse(store.read().enabled) }
    @Test fun `fired one shot only reschedules its own valid weekday`() { val store=MemoryStore(ReminderConfig(true,DayOfWeek.MONDAY.reminderBit(),480)); val alarms=Alarms(); val s=ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")}); s.onAlarmFired(1); assertEquals(setOf(1),alarms.scheduled.keys); s.onAlarmFired(2); assertEquals(setOf(1),alarms.scheduled.keys) }
    @Test fun `notification denial never schedules`() { val store=MemoryStore(); val alarms=Alarms(); val s=ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")},{false}); s.saveAndReschedule(ReminderConfig(true,DayOfWeek.MONDAY.reminderBit(),480)); assertTrue(alarms.scheduled.isEmpty()); assertEquals(7,alarms.cancelled.size) }
    @Test fun `rejected enable stays disabled then can be enabled after choosing a day`() { val store=MemoryStore(); val alarms=Alarms(); val scheduler=ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")}); val vm=ReminderViewModel(store,scheduler); vm.enable(false); assertFalse(vm.state.value.config.enabled); assertTrue(vm.state.value.notificationDenied); vm.setDay(DayOfWeek.MONDAY,true); vm.enable(true); assertTrue(vm.state.value.config.enabled); assertFalse(vm.state.value.notificationDenied); assertEquals(setOf(1),alarms.scheduled.keys) }
    @Test fun `invalid enable remains disabled with configuration error`() { val store=MemoryStore(); val alarms=Alarms(); val vm=ReminderViewModel(store,ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")})); vm.enable(true); assertFalse(vm.state.value.config.enabled); assertTrue(vm.state.value.configurationInvalid); assertTrue(alarms.scheduled.isEmpty()) }
    @Test fun `invalid fired delivery never calls notification callback`() { val store=MemoryStore(ReminderConfig(true,DayOfWeek.MONDAY.reminderBit(),480)); val alarms=Alarms(); val scheduler=ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")}); var shown=false; assertFalse(scheduler.onAlarmFired(2){shown=true}); assertFalse(shown); assertTrue(alarms.cancelled.contains(2)) }
    @Test fun `alarm exception fails closed`() { val store=MemoryStore(); val bad=object:ReminderAlarmPort { override fun cancel(requestCode:Int){}; override fun schedule(requestCode:Int,at:Instant){error("AlarmManager failure")} }; val scheduler=ReminderScheduler(store,bad,{now},{ZoneId.of("UTC")}); assertFalse(scheduler.saveAndReschedule(ReminderConfig(true,DayOfWeek.MONDAY.reminderBit(),480))); assertFalse(store.read().enabled) }
    @Test fun `foreground refresh fails closed after settings revoke and explicit reenable works`() {
        val store=MemoryStore(); val alarms=Alarms(); var allowed=true
        val scheduler=ReminderScheduler(store,alarms,{now},{ZoneId.of("UTC")},{allowed}); val vm=ReminderViewModel(store,scheduler)
        vm.setDay(DayOfWeek.MONDAY,true); vm.enable(true); assertTrue(vm.state.value.config.enabled)
        allowed=false; vm.refresh()
        assertFalse(vm.state.value.config.enabled); assertTrue(vm.state.value.notificationDenied); assertFalse(store.read().enabled); assertTrue(alarms.scheduled.isEmpty())
        allowed=true; vm.enable(true)
        assertTrue(vm.state.value.config.enabled); assertFalse(vm.state.value.notificationDenied); assertEquals(setOf(1),alarms.scheduled.keys)
    }
}
