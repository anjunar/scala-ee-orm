package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// F-C4-10 (docs/wp13/report.md): a foreign key's index is derived only where no key or index of the table leads with
// its columns; the shapes of the stack's video module.

@Table("fc410_video") @TenantScoped
final class Fc410Video extends Root:
  val title = Property("")

@Table("fc410_file") @TenantScoped
final class Fc410File extends Root:
  val name = Property("")

/** The unique key is the foreign key's columns exactly: (tenant, video_id). */
@Table("fc410_job") @TenantScoped @Unique("fc410_job_video_key", "video")
final class Fc410Job extends Root:
  val video = Property(Ref.empty[Fc410Video])

/** The unique key leads with them: (tenant, file_id, seq). */
@Table("fc410_chunk") @TenantScoped @Unique("fc410_chunk_key", "file", "seq")
final class Fc410Chunk extends Root:
  val file = Property(Ref.empty[Fc410File])
  val seq  = Property(0)

/** A longer unique key: (tenant, video_id, generation, name); a composite index naming the tenant leads with the file's. */
@Table("fc410_rendition") @TenantScoped @Unique("fc410_rendition_key", "video", "generation", "name")
@Index("fc410_rendition_file_at_idx", "tenant", "file", "at")
final class Fc410Rendition extends Root:
  val video      = Property(Ref.empty[Fc410Video])
  val file       = Property(Ref.empty[Fc410File])
  val generation = Property(0)
  val name       = Property("")
  val at         = Property(0L)

/** Keys in another order keep the foreign keys' own indexes: (tenant, seq, file_id) and (video_id, at). */
@Table("fc410_mark") @TenantScoped @Unique("fc410_mark_key", "seq", "file")
@Index("fc410_mark_video_at_idx", "video", "at")
final class Fc410Mark extends Root:
  val file  = Property(Ref.empty[Fc410File])
  val video = Property(Ref.empty[Fc410Video])
  val seq   = Property(0)
  val at    = Property(0L)
