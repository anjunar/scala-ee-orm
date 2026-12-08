package com.anjunar.stack.gallery

import com.anjunar.stack.media.{Media, MediaAccess, MediaAccessPolicy, MediaReferences}
import com.anjunar.stack.platform.tenant.CurrentTenant
import com.anjunar.stack.user.security.CurrentIdentity
import jakarta.enterprise.context.{ApplicationScoped, RequestScoped}
import java.util
import java.lang.{Long as JavaLong}
import jakarta.persistence.EntityManager
import scala.jdk.CollectionConverters.*

@ApplicationScoped
class GalleryMediaReferences extends MediaReferences {
  override def references(media: Media, entityManager: EntityManager): Boolean =
    GalleryImage.referencesMedia(media)(using entityManager)
}
