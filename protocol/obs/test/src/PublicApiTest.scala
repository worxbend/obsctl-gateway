package com.worxbend.obsctl.protocol.obs

import java.lang.reflect.{Member, Modifier}
import java.nio.file.{Files, Paths}
import scala.jdk.CollectionConverters.IteratorHasAsScala
import scala.util.Using
import wvlet.uni.test.*

/** SPEC 4.7: the protocol library stays behind this module, so its types must not leak into the public API. */
class PublicApiTest extends UniTest:
  private val LibraryPackage = "com.worxbend.obs.websocket.client"
  private val OwnPackage     = "com.worxbend.obsctl.protocol.obs"

  private def mainClasses: List[Class[?]] =
    val root      = Paths.get(HandshakeCodec.getClass.getProtectionDomain.getCodeSource.getLocation.toURI)
    val directory = root.resolve(OwnPackage.replace('.', '/'))
    Using.resource(Files.list(directory)): files =>
      files.iterator.asScala
        .map(_.getFileName.toString)
        .filter(_.endsWith(".class"))
        .map(file => Class.forName(s"$OwnPackage.${file.stripSuffix(".class")}", false, getClass.getClassLoader))
        .toList

  private def isPublic(member: Member): Boolean = Modifier.isPublic(member.getModifiers) && !member.isSynthetic

  private def publicSignatures(cls: Class[?]): List[String] =
    val members =
      cls.getDeclaredMethods.toList.filter(isPublic).map(_.toGenericString) ++
        cls.getDeclaredFields.toList.filter(isPublic).map(_.toGenericString) ++
        cls.getDeclaredConstructors.toList.filter(isPublic).map(_.toGenericString)
    val parents = Option(cls.getGenericSuperclass).map(_.getTypeName).toList ++
      cls.getGenericInterfaces.map(_.getTypeName)
    (parents ++ members).map(signature => s"${cls.getName}: $signature")

  test("the main classes are found") {
    mainClasses.map(_.getName) shouldContain s"$OwnPackage.HandshakeCodec$$"
  }

  test("no public signature mentions a protocol library type") {
    mainClasses
      .filter(cls => Modifier.isPublic(cls.getModifiers))
      .flatMap(publicSignatures)
      .filter(_.contains(LibraryPackage)) shouldBe Nil
  }
