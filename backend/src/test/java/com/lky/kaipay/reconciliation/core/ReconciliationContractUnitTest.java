package com.lky.kaipay.reconciliation.core;

import org.junit.jupiter.api.Test;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;
import java.lang.reflect.Proxy;
import static org.assertj.core.api.Assertions.*;

class ReconciliationContractUnitTest {
    static final Instant NOW=Instant.parse("2026-10-22T04:00:00Z");
    static AuthorizationSource approved(){
        var s=new AuthorizationSource();s.paymentId=UUID.fromString("30000000-0000-0000-0000-000000000001");s.amount=5000;s.version=1;s.currency="MYR";s.status="AUTHORIZED";s.createdAt=NOW.minusSeconds(3600);s.updatedAt=NOW.minusSeconds(600);
        s.operationPresent=true;s.merchantMatches=true;s.validShape=true;s.namespace="kaipay-sim-auth-v1";s.contractVersion=1;s.operationAmount=5000L;s.operationCurrency="MYR";s.disposition="APPROVED";s.evaluationCount=1L;
        s.operationCreatedAt=NOW.minusSeconds(3000);s.operationUpdatedAt=NOW.minusSeconds(600);s.resultAt=NOW.minusSeconds(600);s.referencePresent=true;s.referenceMatches=true;s.codeMatches=true;s.messageMatches=true;return s;
    }
    @Test void unsupportedAndImpossibleProjectionFailsClosedWithoutSqlConstraintWeakening(){
        var classifier=new AuthorizationClassifier();
        for(String field:List.of("STATUS_NULL","STATUS_UNKNOWN","DISPOSITION_NULL","DISPOSITION_UNKNOWN","CONTRACT","NAMESPACE","COUNT","MISSING_RESULT","SHAPE","MISSING_TIME")){
            var s=approved();switch(field){case "STATUS_NULL"->s.status=null;case "STATUS_UNKNOWN"->s.status="PRIVATE_STATUS";case "DISPOSITION_NULL"->s.disposition=null;case "DISPOSITION_UNKNOWN"->s.disposition="PRIVATE_DISPOSITION";case "CONTRACT"->s.contractVersion=2;case "NAMESPACE"->s.namespace="PRIVATE_NAMESPACE";case "COUNT"->s.evaluationCount=-1L;case "MISSING_RESULT"->s.resultAt=null;case "SHAPE"->s.validShape=false;case "MISSING_TIME"->s.createdAt=null;}
            var result=classifier.classify(s,NOW);assertThat(result.primaryClass()).as(field).isEqualTo("EVIDENCE_INVALID");assertThat(result.evidence().toString()).doesNotContain("PRIVATE_");
        }
    }
    @Test void fingerprintIsCanonicalAndRunIdIndependentWhileInputsRemainDistinct(){
        UUID merchant=UUID.fromString("10000000-0000-0000-0000-000000000001");
        var q=new RunRequest(UUID.randomUUID(),merchant,RunRequest.SCOPE,RunRequest.RULESET,NOW.minusSeconds(86400),NOW.minusSeconds(600),"operator","VERIFICATION");
        var same=new RunRequest(UUID.randomUUID(),merchant,q.scope(),q.ruleset(),q.fromInclusive(),q.cutoffExclusive(),q.actor(),q.reason());assertThat(q.fingerprint()).isEqualTo(same.fingerprint()).matches("[a-f0-9]{64}");
        var changed=new RunRequest(q.runId(),merchant,q.scope(),q.ruleset(),q.fromInclusive().plusNanos(1000),q.cutoffExclusive(),q.actor(),q.reason());assertThat(q.fingerprint()).isNotEqualTo(changed.fingerprint());
        assertThatThrownBy(()->new RunRequest(q.runId(),merchant,q.scope(),q.ruleset(),q.fromInclusive(),q.cutoffExclusive(),"unsafe actor","VERIFICATION")).isInstanceOf(IllegalArgumentException.class);
    }
    /** PostgreSQL keeps microseconds, so a finer time would be stored as another one. */
    @Test void bothTimesAreAcceptedToTheMicrosecondAndNoFiner(){
        var from=NOW.minusSeconds(86400);
        assertThatCode(()->window(from.plusNanos(1000),NOW.plusNanos(1000))).doesNotThrowAnyException();
        assertThatThrownBy(()->window(from.plusNanos(1),NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->window(from,NOW.plusNanos(1))).isInstanceOf(IllegalArgumentException.class);
    }
    private static RunRequest window(Instant from,Instant cutoff){
        return new RunRequest(UUID.randomUUID(),UUID.randomUUID(),RunRequest.SCOPE,RunRequest.RULESET,from,cutoff,"operator","VERIFICATION");
    }
    @Test void exactSevenDayWindowSupportedAndUnsupportedContractRejected(){
        var q=new RunRequest(UUID.randomUUID(),UUID.randomUUID(),RunRequest.SCOPE,RunRequest.RULESET,NOW.minusSeconds(604800),NOW,"operator","VERIFICATION");q.validateNew();
        assertThatThrownBy(()->new RunRequest(q.runId(),q.merchantId(),q.scope(),"AUTHORIZATION_V2",q.fromInclusive(),q.cutoffExclusive(),q.actor(),q.reason()).validateNew()).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void primaryRequestMismatchRetainsIndependentFinalStateAndFieldReasons(){
        var s=approved();s.amount=5001;s.status="FAILED";s.referenceMatches=false;s.codeMatches=false;s.messageMatches=false;
        var result=new AuthorizationClassifier().classify(s,NOW);assertThat(result.primaryClass()).isEqualTo("REQUEST_MISMATCH");
        assertThat(result.reasonCodes()).containsExactly("AMOUNT_DIFFERS","CODE_DIFFERS","MESSAGE_DIFFERS","REFERENCE_DIFFERS","STATE_DIFFERS");
        assertThat(result.evidence()).containsEntry("paymentAmountCents",5001L).containsEntry("operationAmountCents",5000L);
    }
    @Test void aPendingPaymentBecomesAWarningAtFiveMinutes(){
        for(int age:List.of(299,300)){
            var time=NOW.minusSeconds(age);
            var queued=approved();queued.status="CREATED";queued.operationPresent=false;queued.createdAt=time;queued.updatedAt=time;
            var intent=approved();intent.status="PROCESSING";intent.disposition="UNRESOLVED";intent.evaluationCount=0L;intent.resultAt=null;intent.operationCreatedAt=time;intent.operationUpdatedAt=time;
            for(var expected:Map.of("QUEUED",queued,"INTENT_PENDING",intent).entrySet()){
                var result=new AuthorizationClassifier().classify(expected.getValue(),NOW);
                assertThat(result.primaryClass()).isEqualTo(expected.getKey());
                assertThat(result.severity()).as(expected.getKey()+" after "+age+" s").isEqualTo(age<300?"INFO":"WARNING");
                assertThat(result.reasonCodes()).isEqualTo(age<300?List.of():List.of("AGED_PENDING"));
            }
        }
    }
    /** The API and page tests insert their own rows, so they do not check what the classifier writes. */
    @Test void aMatchShowsWhatWasCompared(){
        var result=new AuthorizationClassifier().classify(approved(),NOW);
        assertThat(result.primaryClass()).isEqualTo("MATCHED");assertThat(result.severity()).isEqualTo("INFO");assertThat(result.reasonCodes()).isEmpty();
        assertThat(result.explanation()).contains("evidence match.").doesNotContain("did not match");
        assertThat(result.evidence()).containsEntry("paymentCurrency","MYR").containsEntry("operationCurrency","MYR")
                .containsEntry("paymentCreatedAt","2026-10-22T03:00:00Z").containsEntry("resultAt","2026-10-22T03:50:00Z");
    }
    @Test void acquisitionDeadlineReturnsWithoutWaitingForAnUninterruptibleDriverAndClosesLateConnection()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var aborted=new CountDownLatch(1);
        var driver=new Driver(){
            public Connection connect(String url,Properties p)throws SQLException{
                if(!acceptsURL(url))return null;entered.countDown();
                boolean interrupted=false;while(true){try{release.await();break;}catch(InterruptedException e){interrupted=true;}}
                if(interrupted)Thread.currentThread().interrupt();
                return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{Connection.class},(proxy,method,args)->{if(method.getName().equals("abort")||method.getName().equals("close"))aborted.countDown();return null;});
            }
            public boolean acceptsURL(String url){return url.startsWith("jdbc:reconciliation-delayed:");}
            public DriverPropertyInfo[] getPropertyInfo(String u,Properties p){return new DriverPropertyInfo[0];}
            public int getMajorVersion(){return 1;}public int getMinorVersion(){return 0;}public boolean jdbcCompliant(){return false;}public Logger getParentLogger(){return Logger.getAnonymousLogger();}
        };
        DriverManager.registerDriver(driver);
        try{
            // If the connecting thread has not started by the deadline, open() cancels it and the driver is never entered.
            // Leave 3 of the 15 seconds for a slow start on a busy machine, and discover the installed drivers beforehand
            // so that loading them does not use up that time. Time open() alone, without the assertions around it.
            DriverManager.getDrivers();var elapsed=new AtomicLong();
            assertThatThrownBy(()->{long start=System.nanoTime();
                try{ReconciliationCli.open("jdbc:reconciliation-delayed:test",new Properties(),start-TimeUnit.SECONDS.toNanos(12));}finally{elapsed.set(System.nanoTime()-start);}
            }).isInstanceOf(SQLTimeoutException.class);
            assertThat(entered.await(1,TimeUnit.SECONDS)).isTrue();assertThat(Duration.ofNanos(elapsed.get())).isBetween(Duration.ofSeconds(3),Duration.ofMillis(4700));
            release.countDown();assertThat(aborted.await(2,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->ReconciliationCli.open("jdbc:postgresql://localhost/test?socketTimeout=0",new Properties(),System.nanoTime())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->ReconciliationCli.open("jdbc:postgresql://localhost/test?x=1&connectTimeout=0",new Properties(),System.nanoTime())).isInstanceOf(IllegalArgumentException.class);
        }finally{release.countDown();DriverManager.deregisterDriver(driver);}
    }
}
