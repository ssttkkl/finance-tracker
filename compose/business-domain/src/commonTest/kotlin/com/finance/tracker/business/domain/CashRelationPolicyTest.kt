package com.finance.tracker.business.domain

import kotlin.test.*

class CashRelationPolicyTest {
    private fun endpoint(ref: String,type: String="consumption",amount: String?="-100")=CashRelationEndpoint(ref,"t-$ref",amount?.let(::CashDecimalLiteral),"CNY","account",type,defaultCashRecordSubtype(type))
    private fun roles(kind: String,a: CashRelationEndpoint,b: CashRelationEndpoint,evidence: CashRelationEvidence=CashRelationEvidence())=
        discoverCashRelationRoles(kind,a,b,evidence)
    private fun validate(kind: String,a: CashRelationEndpoint,b: CashRelationEndpoint,roles: Pair<String,String>)=validateCashRelationRoles(kind,a,b,roles.first,roles.second)
    private fun rejected(code: String?=null,action:()->Unit) {val failure=assertFailsWith<CashRelationFailure>(block=action);if(code!=null) assertEquals(code,failure.code)}
    @Test fun rawRoleBoundaryRejectsPrimaryThenSecondaryBeforeRoleErrors() {
        val a = endpoint("expense").copy(amount = CashDecimalLiteral("NaN"))
        val b = endpoint("refund", "refund", "100").copy(active = false)
        rejected("relation_endpoint_incompatible") { validate("unknown", a, b, "wrong" to "wrong") }
        rejected("relation_endpoint_incomplete") { validate("unknown", endpoint("expense"), b, "wrong" to "wrong") }
    }

    @Test fun checkedRoleBoundaryKeepsFinancialErrorOrder() {
        val a = endpoint("first", amount = "-9007199254740993.01")
        val b = endpoint("second", amount = "-9007199254740993.02")
        val roles = "expense" to "expense"
        val cases = listOf(
            b.copy(accountId = "other", currency = "USD") to "relation_account_mismatch",
            b.copy(currency = "USD") to "relation_currency_mismatch",
            b to "relation_amount_invalid",
        )
        for ((secondary, code) in cases) {
            rejected(code) { validate("payment_mirror", a, secondary, roles) }
            rejected(code) {
                validateCheckedCashRelationRoles("payment_mirror", validateCashRelationEndpoint(a),
                    validateCashRelationEndpoint(secondary), roles.first, roles.second)
            }
        }
        val equal = b.copy(amount = CashDecimalLiteral("-9007199254740993.010"))
        validate("payment_mirror", a, equal, roles)
        validateCheckedCashRelationRoles("payment_mirror", validateCashRelationEndpoint(a),
            validateCashRelationEndpoint(equal), roles.first, roles.second)
    }
    @Test fun existingExpenseRoleSurvivesSourceHintRemovalAndTypeChanges() {
        val a=endpoint("expense");val b=endpoint("refund","refund","100");val roles=roles("refund_offset",a,b)
        assertEquals("expense" to "refund",roles)
        for(type in listOf("consumption","refund","investment_out")) validate("refund_offset",a.copy(recordType=type),b,roles)
    }
    @Test fun newNegativeRefundNeedsItsOwnEvidence() {
        val negative=endpoint("negative","refund");val expense=endpoint("expense")
        rejected("relation_role_unproven") {roles("payment_mirror",expense,negative)}
        assertEquals("expense" to "expense",roles("payment_mirror",expense,negative,evidence=CashRelationEvidence(secondaryOriginalExpense=true)))
        rejected("relation_role_unproven") {roles("payment_mirror",negative,negative.copy(componentId="another",transactionId="t-another"),evidence=CashRelationEvidence(primaryOriginalExpense=true))}
    }
    @Test fun newInvestmentRefundUsesOnlyHardKeyPath() {
        val a=endpoint("investment","investment_out");val b=endpoint("refund","refund","100")
        rejected("relation_role_unproven") {roles("refund_offset",a,b)}
        val roles=roles("refund_offset",a,b,evidence=CashRelationEvidence(investmentRefundHardKey=true));validate("refund_offset",a,b,roles)
        rejected {roles("payment_mirror",a,a.copy(componentId="other",transactionId="other"),evidence=CashRelationEvidence(investmentRefundHardKey=true))}
    }
    @Test fun p2pReturnKeepsDistinctRolesAndHardKeyEvidence() {
        val a=endpoint("out","transfer_reversal");val b=endpoint("in","transfer_reversal","100")
        rejected("relation_role_unproven") {roles("refund_offset",a,b)}
        val roles=roles("refund_offset",a,b,CashRelationEvidence(p2pReturnHardKey=true));assertEquals("p2p_out" to "p2p_in",roles)
        validate("refund_offset",a,b,roles);rejected {validate("refund_offset",a,b.copy(recordType="income"),roles)}
    }
    @Test fun standardTransferRolesKeepWithdrawalAndRepayment() {
        for((out,incoming) in listOf("transfer_out" to "transfer_in","withdrawal_out" to "withdrawal_in","repayment" to "repayment")) {
            val a=endpoint("out",out);val b=endpoint("in",incoming,"100");val expected="outgoing" to "incoming"
            assertEquals(expected,roles("transfer_pair",a,b));validate("transfer_pair",a,b,expected)
        }
    }
    @Test fun transferRecordSubtypesNeedNotMatch() {
        for(subtype in listOf("cross_border_remittance","internal_account_transfer")) validate("transfer_pair",endpoint("out","transfer_out").copy(recordSubtype=subtype),endpoint("in","transfer_in","100"),"outgoing" to "incoming")
    }
    @Test fun currencyExchangeRetainsBothExistingShapes() {
        for(kind in listOf("fx","internal")) {
            val a=endpoint("out",if(kind=="fx") "fx_out" else "transfer_out");val b=endpoint("in",if(kind=="fx") "fx_in" else "transfer_in","10").copy(currency="USD")
            assertEquals("outgoing" to "incoming",roles("transfer_pair",a,b));validate("transfer_pair",a,b,"outgoing" to "incoming")
        }
    }
    @Test fun crossCurrencyRemittanceAllowsDifferentIncomingSubtype() {
        validate("transfer_pair",endpoint("out","transfer_out").copy(recordSubtype="cross_border_remittance"),endpoint("in","transfer_in","10").copy(currency="USD",accountId="other"),"outgoing" to "incoming")
    }
    @Test fun invalidRefundEndpointIsRejected() {
        val refund=endpoint("refund","refund","100")
        for(b in listOf(refund.copy(recordType="income"),refund.copy(recordSubtype="currency_exchange"),refund.copy(state="draft"),refund.copy(active=false),refund.copy(amount=null),
            refund.copy(amount=CashDecimalLiteral("0")),refund.copy(amount=CashDecimalLiteral("-1")),refund.copy(currency=null),refund.copy(accountId=null)))
            rejected {validate("refund_offset",endpoint("expense"),b,"expense" to "refund")}
    }
    @Test fun roleCheckDoesNotReplaceFinancialFinalGraphCheck() {
        val a=endpoint("expense");val b=endpoint("refund","refund","101")
        validate("refund_offset",a,b,"expense" to "refund");rejected("relation_account_mismatch") {validate("refund_offset",a,b.copy(accountId="other"),"expense" to "refund")}
    }
    @Test fun mirrorRolesCannotMixRefundAndExpenseOrAcceptNewIncomeType() {
        val a=endpoint("expense");val b=endpoint("refund","refund","100");val other=b.copy(componentId="another",transactionId="another")
        rejected {validate("payment_mirror",a,b,"expense" to "refund")};validate("payment_mirror",b,other,"refund" to "refund")
        rejected {validate("payment_mirror",b.copy(recordType="income"),other,"refund" to "refund")}
    }
    @Test fun roleGateRejectsEveryOriginalNonexactFinancialInput() {
        for(amount in listOf(Double.NaN,0.1,CashDecimalLiteral("NaN"),CashDecimalLiteral("1e21")))
            rejected {validate("refund_offset",endpoint("expense"),endpoint("refund","refund","100").copy(amount=amount),"expense" to "refund")}
    }
    @Test fun closureIncludesDissolvedOldMembersAndNewMembersOnly() {
        val old=listOf(CashRelationLink("old","a","b",state="confirmed"),CashRelationLink("unrelated","x","y",state="confirmed"))
        val fresh=listOf(CashRelationLink("new","b","c",state="confirmed"))
        assertEquals(setOf("a","b","c"),affectedCashRelationClosure(setOf("a"),old,fresh));assertEquals(setOf("z"),affectedCashRelationClosure(setOf("z"),old,fresh))
    }
    @Test fun draftIgnoredAndInactiveEdgesDoNotMergeClosure() {
        val links=listOf(CashRelationLink("draft","a","b"),CashRelationLink("ignored","a","c",state="ignored"),CashRelationLink("inactive","a","d",state="confirmed",active=false))
        assertEquals(setOf("a"),affectedCashRelationClosure(setOf("a"),links,emptyList<Any>()))
    }
    @Test fun refundDiamondMirrorChangesShareOneAtomicGroup() {
        val old=listOf(CashRelationLink("refund-platform","pa","pb",state="confirmed"),CashRelationLink("refund-bank","ba","bb",state="confirmed"))
        val changes=listOf(CashRelationLink("expense-mirror","pa","ba"),CashRelationLink("refund-mirror","pb","bb"),CashRelationLink("independent","x","y"))
        assertEquals(listOf(listOf("expense-mirror","refund-mirror"),listOf("independent")),cashRelationCommitGroups(old,changes))
    }
    @Test fun sharedEndpointsOldGroupsAndExplicitDraftDependenciesAreAtomic() {
        val old=listOf(CashRelationLink("old","a","b",state="confirmed"))
        val changes=listOf(CashRelationLink("delete","a",null),CashRelationLink("new","b","c"),CashRelationLink("other","c","d"),CashRelationLink("draft-1","x",null,decisionGroupId="together"),CashRelationLink("draft-2","y",null,decisionGroupId="together"))
        assertEquals(listOf(listOf("delete","new","other"),listOf("draft-1","draft-2")),cashRelationCommitGroups(old,changes))
    }
    @Test fun commitGroupingIsStableWithoutUnchosenDraftEdges() {
        val old=listOf(CashRelationLink("not-confirmed","a","b"));val changes=listOf(CashRelationLink("z","a","c"),CashRelationLink("a","b","d"))
        val expected=listOf(listOf("a"),listOf("z"));assertEquals(expected,cashRelationCommitGroups(old,changes));assertEquals(expected,cashRelationCommitGroups(old.reversed(),changes.reversed()))
    }
    @Test fun duplicateOperationsAreNotSilentlyLost() {
        rejected("relation_change_duplicate") {cashRelationCommitGroups(emptyList<Any>(),listOf(CashRelationLink("same","a","b"),CashRelationLink("same","c","d")))}
    }
    @Test fun candidateTypePrefilterContainsEveryValidRolePair() {
        data class Case(val kind:String,val roles:Pair<String,String>,val a:String,val b:String,val bType:String,
            val currency:String="CNY",val account:String="1")
        val cases=listOf(Case("payment_mirror","expense" to "expense","-1","-1","consumption"),
            Case("payment_mirror","refund" to "refund","1","1","refund"),
            Case("refund_offset","expense" to "refund","-1","1","refund"),
            Case("refund_offset","expense" to "refund","0","0","refund"),
            Case("refund_offset","p2p_out" to "p2p_in","-1","1","transfer_reversal"),
            Case("transfer_pair","outgoing" to "incoming","-1","1","transfer_in",account="2"),
            Case("transfer_pair","outgoing" to "incoming","-1","1","withdrawal_in",account="2"),
            Case("transfer_pair","outgoing" to "incoming","-1","1","repayment",account="2"),
            Case("transfer_pair","outgoing" to "incoming","-1","1","transfer_in","USD"),
            Case("transfer_pair","outgoing" to "incoming","-1","1","transfer_in",account="2"))
        var accepted=0
        for(case in cases) for(first in cashRecordTypes) for(second in cashRecordTypes) {
            val a=CashRelationEndpoint("1","1",CashDecimalLiteral(case.a),"CNY","1",first,defaultCashRecordSubtype(first))
            val b=CashRelationEndpoint("2","2",CashDecimalLiteral(case.b),case.currency,case.account,second,defaultCashRecordSubtype(second))
            try {validate(case.kind,a,b,case.roles)} catch (_: CashRelationFailure) {continue}
            accepted++
            assertTrue(second in cashRelationCandidateTypes(setOf(first)), "missing second=$second for first=$first kind=${case.kind} roles=${case.roles}")
            assertTrue(first in cashRelationCandidateTypes(setOf(second)), "missing first=$first for second=$second kind=${case.kind} roles=${case.roles}")
        }
        assertTrue(accepted>0)
    }
    @Test fun fundingRoleKeepsFiniteFloatAcceptanceWithoutRelaxingEndpointDecimalType() {
        for(amount in listOf<Any>(-0.1,-0.1f)) assertTrue(cashFundingRoleCompatible("cash_to_investment",amount,"investment_out"))
        for(amount in listOf<Any>(0.1,0.1f)) assertTrue(cashFundingRoleCompatible("investment_to_cash",amount,"investment_in"))
        for(amount in listOf(Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,Float.NaN,Float.POSITIVE_INFINITY,true,false))
            assertFalse(cashFundingRoleCompatible("investment_to_cash",amount,"investment_in"))
        for(amount in listOf<Any>(0.1,0.1f)) rejected("relation_endpoint_incomplete") {
            validateCashRelationEndpoint(endpoint("refund","refund","100").copy(amount=amount))
        }
    }
    @Test fun exactSignsAndMagnitudeKeepDecimalRepresentationsAndZeroRefunds() {
        val outgoing=endpoint("out","transfer_out","-99999999999999999999.123456789012345678")
        val incoming=endpoint("in","transfer_in","99999999999999999999.123456789012345678")
        validate("transfer_pair",outgoing,incoming,"outgoing" to "incoming")
        rejected("relation_amount_invalid") { validate("transfer_pair",outgoing,incoming.copy(amount=CashDecimalLiteral("99999999999999999999.123456789012345677")),"outgoing" to "incoming") }
        validate("refund_offset",endpoint("zero","consumption","-0E+999999999999999999"),endpoint("refund","refund","0"),"expense" to "refund")
        validate("payment_mirror",endpoint("a",amount="-1.2300"),endpoint("b",amount="-1.23"),"expense" to "expense")
    }
    @Test fun groupingUsesCodePointOrderAndReturnedCollectionsCannotBeMutated() {
        val supplementary=charArrayOf(0xd800.toChar(),0xdc00.toChar()).concatToString()
        val bmp=0xe000.toChar().toString()
        val changes=listOf(CashRelationLink(supplementary,"a","b"),CashRelationLink(bmp,"a","c"))
        val groups=cashRelationCommitGroups(emptyList<Any>(),changes)
        assertEquals(listOf(listOf(bmp,supplementary)),groups)
        assertEquals(groups,cashRelationCommitGroups(emptyList<Any>(),changes.reversed()))
        assertFails { (groups as MutableList).clear() }
        assertFails { (groups.single() as MutableList).clear() }
        val closure=affectedCashRelationClosure(listOf("a"),listOf(CashRelationLink("r","a","b",state="confirmed")),emptyList<Any>())
        assertEquals(setOf("a","b"),closure);assertFails { (closure as MutableSet).clear() }
        val candidates=cashRelationCandidateTypes(setOf("refund"))
        assertEquals(setOf("consumption","refund","investment_out"),candidates)
        assertFails { (candidates as MutableSet).clear() }
        val iterator = candidates.iterator()
        repeat(candidates.size) { assertTrue(iterator.hasNext()); iterator.next() }
        assertFalse(iterator.hasNext())
        assertFailsWith<NoSuchElementException> { iterator.next() }
        val mutation = candidates.iterator()
        mutation.next()
        assertFails { (mutation as MutableIterator).remove() }
        assertEquals(setOf("consumption", "refund", "investment_out"), candidates)
        assertFailsWith<NoSuchElementException> { RelationSet(emptySet<String>()).iterator().next() }
    }

}
