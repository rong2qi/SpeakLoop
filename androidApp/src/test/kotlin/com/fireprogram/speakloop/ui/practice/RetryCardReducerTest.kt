package com.fireprogram.speakloop.ui.practice

import com.fireprogram.speakloop.contract.v1.*
import org.junit.Assert.*
import org.junit.Test

class RetryCardReducerTest {
    @Test fun `highest conversation sequence wins and same sequence replay cannot replace reference`() {
        val r=RetryCardReducer(); r.apply(AudioTurnKind.CONVERSATION,"card-a",null,4,"I enjoy visiting the park",policy("card-a",3,0))
        r.apply(AudioTurnKind.CONVERSATION,"card-b",null,3,"We often practice after work",policy("card-b",3,0))
        r.apply(AudioTurnKind.CONVERSATION,"card-a",null,4,"This replay must never win",policy("card-a",3,1))
        assertEquals("card-a",r.card?.cardId); assertEquals("I enjoy visiting the park",r.card?.referenceText); assertEquals(0,r.card?.policy?.used)
    }
    @Test fun `scripted policy updates exact card once and old scripted result cannot roll it back`() {
        val r=RetryCardReducer(); r.apply(AudioTurnKind.CONVERSATION,"card",null,5,"I enjoy visiting the park",policy("card",3,0))
        r.apply(AudioTurnKind.SCRIPTED,"try-1","card",7,null,policy("card",3,1)); r.apply(AudioTurnKind.SCRIPTED,"try-old","card",6,null,policy("card",3,0))
        assertEquals(1,r.card?.policy?.used); assertEquals(7L,r.card?.lastPolicySequence)
        r.apply(AudioTurnKind.SCRIPTED,"wrong","other",8,null,policy("other",1,1)); assertEquals("card",r.card?.cardId)
    }
    @Test fun `abstained-style policy still consumes remaining and degraded zero is not retryable`() {
        val r=RetryCardReducer(); r.apply(AudioTurnKind.CONVERSATION,"card",null,1,"I enjoy visiting the park",policy("card",1,0,ScriptedRetryBudgetMode.DEGRADED))
        r.apply(AudioTurnKind.SCRIPTED,"try","card",2,null,policy("card",1,1,ScriptedRetryBudgetMode.DEGRADED))
        assertEquals(0,r.card?.policy?.remaining); assertFalse(r.card!!.policy.canRetry)
    }
    private fun policy(card:String,limit:Int,used:Int,mode:ScriptedRetryBudgetMode=ScriptedRetryBudgetMode.NORMAL)=ScriptedRetryPolicy(card,mode,limit,used,(limit-used).coerceAtLeast(0),if(used>0)used else null,used<limit)
}
