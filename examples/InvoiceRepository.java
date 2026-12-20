package demo;

import org.springframework.data.jpa.repository.*;

public interface InvoiceRepository extends JpaRepository<Invoice, Long> {
    @Modifying
    @Query(value = "update invoice set status = 'PAID' where number = :number", nativeQuery = true)
    int markPaid(String number);
}
