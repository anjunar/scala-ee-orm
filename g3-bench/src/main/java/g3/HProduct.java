package g3;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.util.UUID;

@Entity
@Table(name = "product")
public class HProduct {
  @Id public UUID id;
  @Version public long version;
  @Column(nullable = false) public String name;
  @Column(nullable = false) public BigDecimal price;
}
