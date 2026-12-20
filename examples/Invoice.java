package demo;

import jakarta.persistence.*;
import org.hibernate.annotations.Filter;

@Entity
@Table(name = "invoice")
@Filter(name = "tenantFilter", condition = "tenant_id = :tenantId")
public class Invoice {
    @Id Long id;
    @Column(unique = true) String number;
    Long tenantId;
}
