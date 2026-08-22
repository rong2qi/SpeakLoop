package com.fireprogram.speakloop.server.provider
import com.fireprogram.speakloop.contract.v1.*
class FakeAssessmentProvider(private val enabled:Boolean=true):AssessmentProvider {
 override val providerId="fake-assessment"
 override fun capability()=ProviderCapability(providerId,"Deterministic fake assessment",if(enabled)ProviderAvailability.AVAILABLE else ProviderAvailability.DISABLED,listOf("offline"),listOf("abstained-evidence"),if(enabled) emptyList() else listOf("disabled"))
 override suspend fun assess(request:AssessmentTurnRequest)=AssessmentResponse(null,PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED,providerId=providerId,modelVersion="fake-assessment-v1",abstainReason="FAKE_ASSESSMENT_NO_SCORE"),"fake-assessment-v1")
}
