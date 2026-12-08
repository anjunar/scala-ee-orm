package g3;

import jakarta.persistence.*;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.hibernate.annotations.BatchSize;

@Entity
@Table(name = "order_line")
public class HOrderLine {
  @Id public UUID id;
  @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "product_id") public HProduct product;
  @Column(nullable = false) public int quantity;

  @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
  @JoinColumn(name = "order_line_id", nullable = false)
  @BatchSize(size = 32)
  public Set<HDiscount> discounts = new HashSet<>();
}
