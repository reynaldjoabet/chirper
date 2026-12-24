package controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static play.mvc.Http.Status.NOT_FOUND;
import static play.mvc.Http.Status.OK;
import static play.test.Helpers.GET;
import static play.test.Helpers.POST;
import static play.test.Helpers.route;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;

import models.Tweet;
import models.User;
import play.libs.Json;
import play.mvc.Http;
import play.test.WithApplication;
import repository.ChirpRepository;
import repository.TweetRepository;
import repository.UserRepository;

/** The one-time codes behind registration and password reset, and other writes that can race. */
public class AuthV1ControllerTest extends WithApplication {

  private static final String EMAIL = "ada@example.com";
  private static final String OTHER = "eve@example.com";
  private static final String PASSWORD = "correct-horse";
  private static final String NEW_PASSWORD = "battery-staple";

  @Override
  protected play.Application provideApplication() {
    return new play.inject.guice.GuiceApplicationBuilder()
        .configure(
            "db.default.url",
            "jdbc:h2:mem:test-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1")
        .build();
  }

  private UserRepository users() {
    return app.injector().instanceOf(UserRepository.class);
  }

  private User user(String email) {
    return users().findByEmail(email).orElseThrow();
  }

  private int post(String path, ObjectNode body) {
    return route(
            app, new Http.RequestBuilder().method(POST).uri("/ui/v1/auth/" + path).bodyJson(body))
        .status();
  }

  private int activate(String code) {
    String uri = "/ui/v1/auth/registration/activate/" + code;
    return route(app, new Http.RequestBuilder().method(GET).uri(uri)).status();
  }

  private static ObjectNode email(String email) {
    return Json.newObject().put("email", email);
  }

  private int confirm(String email, String password) {
    return post("registration/confirm", email(email).put("password", password));
  }

  private int login(String email, String password) {
    return post("login", email(email).put("password", password));
  }

  private int reset(String email, String code, String password) {
    ObjectNode body = email(email).put("password", password).put("password2", password);
    return post("reset", code == null ? body : body.put("code", code));
  }

  /** Starts a registration and returns its activation code. */
  private String startRegistration(String email) {
    String name = email.substring(0, email.indexOf('@'));
    assertEquals(OK, post("registration/check", email(email).put("username", name)));
    assertEquals(OK, post("registration/code", email(email)));
    return user(email).activationCode;
  }

  private void register(String email) {
    assertEquals(OK, activate(startRegistration(email)));
    assertEquals(OK, confirm(email, PASSWORD));
  }

  private String requestReset(String email) {
    assertEquals(OK, post("forgot", email(email)));
    return user(email).passwordResetCode;
  }

  @Test
  public void registersThenLogsIn() {
    register(EMAIL);
    assertEquals(OK, login(EMAIL, PASSWORD));
  }

  @Test
  public void confirmIsRefusedBeforeActivation() {
    startRegistration(EMAIL);
    assertEquals(NOT_FOUND, confirm(EMAIL, PASSWORD));
    assertEquals("", user(EMAIL).passwordHash);
  }

  @Test
  public void confirmNeverReplacesAPassword() {
    register(EMAIL);
    assertEquals(NOT_FOUND, confirm(EMAIL, NEW_PASSWORD));
    assertEquals(OK, login(EMAIL, PASSWORD));
  }

  @Test
  public void activationCodeWorksOnce() {
    String code = startRegistration(EMAIL);
    assertEquals(OK, activate(code));
    assertEquals(NOT_FOUND, activate(code));
  }

  @Test
  public void resetNeedsTheCode() {
    register(EMAIL);
    // Without a pending reset the stored code is NULL, which nothing may match.
    assertEquals(NOT_FOUND, reset(EMAIL, null, NEW_PASSWORD));
    requestReset(EMAIL);
    assertEquals(NOT_FOUND, reset(EMAIL, null, NEW_PASSWORD));
    assertEquals(NOT_FOUND, reset(EMAIL, "wrong", NEW_PASSWORD));
    assertEquals(OK, login(EMAIL, PASSWORD));
  }

  @Test
  public void resetRefusesAnotherAccountsCode() {
    register(EMAIL);
    register(OTHER);
    requestReset(EMAIL);
    assertEquals(NOT_FOUND, reset(EMAIL, requestReset(OTHER), NEW_PASSWORD));
    assertEquals(OK, login(EMAIL, PASSWORD));
  }

  @Test
  public void resetCodeWorksOnce() {
    register(EMAIL);
    String code = requestReset(EMAIL);
    assertEquals(OK, reset(EMAIL, code, NEW_PASSWORD));
    assertEquals(OK, login(EMAIL, NEW_PASSWORD));
    assertNull(user(EMAIL).passwordResetCode);
    assertEquals(NOT_FOUND, reset(EMAIL, code, PASSWORD));
  }

  @Test
  public void resetCodeWorksForOneOfManyCallers() throws Exception {
    register(EMAIL);
    String code = requestReset(EMAIL);
    UserRepository users = users();
    List<Boolean> results = atOnce(8, () -> users.resetPassword(EMAIL, code, "hash"));
    assertEquals(1, results.stream().filter(won -> won).count());
  }

  @Test
  public void simultaneousLikesNeverFail() throws Exception {
    register(EMAIL);
    User ada = user(EMAIL);
    TweetRepository tweets = app.injector().instanceOf(TweetRepository.class);
    for (int round = 0; round < 20; round++) {
      Tweet tweet = tweets.create(ada, "tweet " + round);
      // Rethrows what any caller threw. Unhandled, the unique constraint made some of these fail.
      atOnce(8, () -> tweets.toggleLike(ada.id, tweet.id));
    }
  }

  @Test
  public void timelineIsLimited() {
    ChirpRepository chirps = app.injector().instanceOf(ChirpRepository.class);
    for (int i = 0; i < ChirpRepository.MAX_LISTED + 1; i++) {
      chirps.create("ada", "chirp " + i);
    }
    var listed = chirps.list(java.util.Optional.of("ada"));
    assertEquals(ChirpRepository.MAX_LISTED, listed.size());
    assertEquals("chirp " + ChirpRepository.MAX_LISTED, listed.get(0).body);
    assertNotNull(listed.get(0).createdAt);
  }

  private static <T> List<T> atOnce(int callers, Callable<T> call) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(callers);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<T>> futures = new ArrayList<>();
      for (int i = 0; i < callers; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return call.call();
                }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get());
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }
}
