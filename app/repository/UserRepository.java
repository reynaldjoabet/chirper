package repository;

import java.util.Optional;

import io.ebean.Database;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import models.User;

/**
 * Ebean-backed user store. Uniqueness of handles is enforced by the database constraint
 * (uq_users_handle), not a check-then-insert — a concurrent duplicate register loses with
 * io.ebean.DuplicateKeyException rather than slipping through a race.
 *
 * <p>Every method blocks on a connection: callers run them on {@link DatabaseExecutionContext}.
 */
@Singleton
public class UserRepository {

  private final Database db;

  @Inject
  public UserRepository(Database db) {
    this.db = db;
  }

  /** Throws io.ebean.DuplicateKeyException when the handle is taken. */
  public User create(String handle, String passwordHash) {
    User user = new User(handle, passwordHash);
    user.save();
    return user;
  }

  public Optional<User> findById(long id) {
    return Optional.ofNullable(User.find.byId(id));
  }

  public Optional<User> findByHandle(String handle) {
    return Optional.ofNullable(User.find.query().where().eq("handle", handle).findOne());
  }

  public Optional<User> findByEmail(String email) {
    return Optional.ofNullable(User.find.query().where().eq("email", email).findOne());
  }

  public Optional<User> findByPasswordResetCode(String code) {
    return Optional.ofNullable(
        User.find.query().where().eq("passwordResetCode", code).findOne());
  }

  // One-time values are used up by the statement that checks them, never by a read followed by a
  // save: with two requests at once, only one sees a changed row. False means "not valid (any more)".

  /** Uses up an activation code. */
  public boolean activate(String code) {
    return db.sqlUpdate(
                "update users set active = true, activation_code = null where activation_code = :code")
            .setParameter("code", code)
            .execute()
        == 1;
  }

  /** Sets the first password of an activated account. Never replaces a password already set. */
  public boolean setInitialPassword(String email, String passwordHash) {
    return db.sqlUpdate(
                "update users set password_hash = :hash"
                    + " where email = :email and active = true and password_hash = ''")
            .setParameter("hash", passwordHash)
            .setParameter("email", email)
            .execute()
        == 1;
  }

  /** Uses up a reset code. The code must belong to the account the email names. */
  public boolean resetPassword(String email, String code, String passwordHash) {
    return db.sqlUpdate(
                "update users set password_hash = :hash, active = true, password_reset_code = null"
                    + " where email = :email and password_reset_code = :code")
            .setParameter("hash", passwordHash)
            .setParameter("email", email)
            .setParameter("code", code)
            .execute()
        == 1;
  }
}
