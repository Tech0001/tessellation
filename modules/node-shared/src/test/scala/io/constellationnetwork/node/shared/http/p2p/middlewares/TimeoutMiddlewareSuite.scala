package io.constellationnetwork.node.shared.http.p2p.middlewares

import java.util.concurrent.TimeoutException

import cats.effect.syntax.all._
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all._

import scala.concurrent.duration._

import com.comcast.ip4s._
import org.http4s._
import org.http4s.client.Client
import org.http4s.dsl.io._
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import weaver.SimpleIOSuite

object TimeoutMiddlewareSuite extends SimpleIOSuite {

  test("withTimeout releases every acquired client resource when acquisition races the timeout") {
    for {
      leaked <- Ref.of[IO, Int](0)
      baseClient = Client[IO] { _ =>
        Resource
          .make(leaked.update(_ + 1))(_ => leaked.update(_ - 1))
          .evalMap(_ => IO.sleep(1.milli).as(Response[IO](Status.Ok)))
      }
      timedClient = TimeoutMiddleware.withTimeout(baseClient, 1.milli)
      req = Request[IO](Method.GET, Uri.unsafeFromString("http://127.0.0.1/probe"))
      _ <- (1 to 400).toList.parTraverseN(16) { _ =>
        timedClient.run(req).use_.attempt.void
      }
      remaining <- leaked.get
    } yield expect.eql(0, remaining)
  }

  test("withTimeout does not exhaust EmberClient pool permits under repeated timeouts") {
    val routes = HttpRoutes
      .of[IO] {
        case GET -> Root / "slow" =>
          IO.sleep(5.millis) *> Ok("ok")
        case GET -> Root / "fast" =>
          Ok("ok")
      }
      .orNotFound

    val resources = for {
      server <- EmberServerBuilder
        .default[IO]
        .withHost(ipv4"127.0.0.1")
        .withPort(port"0")
        .withHttpApp(routes)
        .build
      client <- EmberClientBuilder
        .default[IO]
        .withMaxTotal(4)
        .withMaxPerKey(_ => 4)
        .withIdleTimeInPool(5.seconds)
        .withTimeout(10.seconds)
        .build
    } yield (server.address.getPort, client)

    resources.use {
      case (port, client) =>
        val slowUri = Uri.unsafeFromString(s"http://127.0.0.1:$port/slow")
        val fastUri = Uri.unsafeFromString(s"http://127.0.0.1:$port/fast")
        val timedClient = TimeoutMiddleware.withTimeout(client, 3.millis)

        for {
          outcomes <- (1 to 120).toList.parTraverseN(8) { _ =>
            timedClient.expect[String](slowUri).attempt
          }
          sawTimeout = outcomes.exists {
            case Left(_: TimeoutException) => true
            case _                         => false
          }
          // After the timeout storm, all 4 pool permits must still be available.
          check <- (1 to 4).toList
            .parTraverse(_ => client.expect[String](fastUri))
            .timeout(5.seconds)
        } yield expect(sawTimeout) && expect.eql(List.fill(4)("ok"), check)
    }
  }
}
