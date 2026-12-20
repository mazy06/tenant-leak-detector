package demo;

import org.hibernate.Session;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.web.bind.annotation.*;

@RestController
public class InvoiceController {
    private final InvoiceRepository invoices;

    InvoiceController(InvoiceRepository invoices) { this.invoices = invoices; }

    @GetMapping("/invoices/{id}")
    Invoice show(@PathVariable Long id) {
        return invoices.findById(id).orElseThrow();
    }

    @Cacheable("last-invoice")
    public Invoice last() {
        return invoices.findAll().get(0);
    }

    void enable(Session session, Long tenantId) {
        session.enableFilter("tenantFilter").setParameter("tenantId", tenantId);
    }
}
