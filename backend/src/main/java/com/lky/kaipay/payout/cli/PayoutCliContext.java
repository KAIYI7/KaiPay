package com.lky.kaipay.payout.cli;

import com.lky.kaipay.ledger.repository.AccountRepository;
import com.lky.kaipay.ledger.service.AccountProvisioningService;
import com.lky.kaipay.ledger.service.LedgerService;
import com.lky.kaipay.merchant.repository.MerchantRepository;
import com.lky.kaipay.payout.repository.PayoutRepository;
import com.lky.kaipay.payout.service.PayoutService;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * The payout command's whole Spring context: a datasource, JPA, transactions, the ledger services and the payout
 * service. It has no web server, Flyway, Kafka, scheduler, outbox publisher or webhook worker.
 *
 * <p>Deliberately not a {@code @Configuration}: the application's component scan must never pick it up.
 */
@ImportAutoConfiguration({
        PropertyPlaceholderAutoConfiguration.class,
        DataSourceAutoConfiguration.class,
        HibernateJpaAutoConfiguration.class,
        TransactionAutoConfiguration.class
})
@EntityScan(basePackages = "com.lky.kaipay")
@EnableJpaRepositories(basePackageClasses = {AccountRepository.class, MerchantRepository.class, PayoutRepository.class})
@Import({AccountProvisioningService.class, LedgerService.class, PayoutService.class})
class PayoutCliContext {
}
