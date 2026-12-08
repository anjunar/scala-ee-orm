package g3;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.BatchSize;

/** The ORM's Order aggregate (poc-tests Model.scala) mapped by Hibernate onto the same tables (G3). */
@Entity
@Table(name = "orders")
public class HOrder {
  @Id public UUID id;
  @Version public long version;
  @Column(nullable = false) public String status;
  @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "customer_id") public HCustomer customer;
  public String note;
  @Column(name = "created_at", insertable = false, updatable = false) public Instant createdAt;

  @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
  @JoinColumn(name = "order_id", nullable = false)
  @OrderColumn(name = "position")
  @BatchSize(size = 16)
  public List<HOrderLine> lines = new ArrayList<>();

  @OneToOne(mappedBy = "order", fetch = FetchType.LAZY)
  public HShipment shipment;
}
