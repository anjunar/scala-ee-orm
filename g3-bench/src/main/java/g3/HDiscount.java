package g3;

import jakarta.persistence.*;
import java.util.UUID;

@Entity
@Table(name = "discount")
public class HDiscount {
  @Id public UUID id;
  @Column(nullable = false) public String code;
  @Column(nullable = false) public int percent;
}
