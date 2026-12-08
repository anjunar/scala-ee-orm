package g3;

import jakarta.persistence.*;
import java.util.UUID;

@Entity
@Table(name = "customer")
public class HCustomer {
  @Id public UUID id;
  @Version public long version;
  @Column(nullable = false) public String name;
}
