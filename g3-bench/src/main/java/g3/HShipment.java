package g3;

import jakarta.persistence.*;
import java.util.UUID;

@Entity
@Table(name = "shipment")
public class HShipment {
  @Id public UUID id;
  @OneToOne(fetch = FetchType.LAZY) @JoinColumn(name = "order_id", nullable = false) public HOrder order;
  @Column(nullable = false) public String carrier;
}
