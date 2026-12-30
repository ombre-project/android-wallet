// SPDX-License-Identifier: BSD-3-Clause
//
// The bridge from Kotlin to Ombre's wallet library, whose interface is src/wallet/api/wallet2_api.h in Ombre's source.
// docs/architecture.md, section 6, has the rules that this file follows. The other side is Native.kt.
//
// Kotlin sees three functions:
//
//   call     calls one function of the library: it takes the number of the function in the table at the end of this
//            file, the wallet, and what the function needs
//   stop     tells the wallet to end its refresh early; any thread may call it
//   height   how far the refresh is; any thread may call it
//
// Requests and answers are bytes: numbers have 8 of them, the highest first, and before a text comes its length in
// bytes, as a number. Texts are UTF-8. The first byte of an answer is 1. If it is 0, the call failed, and a text says
// why. No C++ exception leaves this file.
#include <jni.h>
#include <string.h>
#include <wallet2_api.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <exception>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <utility>
#include <vector>

namespace {

using namespace Monero;

/** What a function throws if the library refuses something. The text goes to Kotlin. */
struct Refusal {
  std::string reason;
};

/** Memory that is overwritten before it is given back. Requests and answers can have secrets in them. */
template <typename T>
struct Wiping {
  using value_type = T;
  Wiping() = default;
  template <typename U>
  Wiping(const Wiping<U> &) {}
  T *allocate(size_t count) { return std::allocator<T>().allocate(count); }
  void deallocate(T *memory, size_t count) {
    explicit_bzero(memory, count * sizeof(T));
    std::allocator<T>().deallocate(memory, count);
  }
  friend bool operator==(const Wiping &, const Wiping &) { return true; }
  friend bool operator!=(const Wiping &, const Wiping &) { return false; }
};
using Bytes = std::vector<uint8_t, Wiping<uint8_t>>;

/** A text that is overwritten at the end of its life. The library takes and gives texts as std::string only. */
class Text {
 public:
  explicit Text(std::string &&text) : text_(std::move(text)) {}
  Text(const Text &) = delete;
  Text &operator=(const Text &) = delete;
  ~Text() { explicit_bzero(&text_[0], text_.size()); }
  operator const std::string &() const { return text_; }

 private:
  std::string text_;
};

/** What Kotlin wants. It has to be read to the end. */
class Request {
 public:
  explicit Request(const Bytes &bytes) : next_(bytes.data()), end_(bytes.data() + bytes.size()) {}

  uint64_t number() {
    uint64_t number = 0;
    for (const uint8_t *last = take(8); last != next_; ++last) number = number << 8 | *last;
    return number;
  }

  uint32_t index() {
    const uint64_t number = this->number();
    if (number > UINT32_MAX) throw Refusal{"bridge: this number is too large"};
    return static_cast<uint32_t>(number);
  }

  bool flag() { return number() != 0; }

  Text text() {
    const uint64_t size = number();
    return Text(std::string(reinterpret_cast<const char *>(take(size)), size));
  }

  void end() const {
    if (next_ != end_) throw Refusal{"bridge: the request is longer than expected"};
  }

 private:
  const uint8_t *take(uint64_t size) {
    if (size > static_cast<uint64_t>(end_ - next_)) throw Refusal{"bridge: the request is shorter than expected"};
    const uint8_t *begin = next_;
    next_ += size;
    return begin;
  }

  const uint8_t *next_;
  const uint8_t *end_;
};

class Answer {
 public:
  Answer() : bytes_{1} {}

  void number(uint64_t number) {
    for (int shift = 56; shift >= 0; shift -= 8) bytes_.push_back(static_cast<uint8_t>(number >> shift));
  }

  void text(const std::string &text) {
    number(text.size());
    bytes_.insert(bytes_.end(), text.begin(), text.end());
  }

  void texts(const std::vector<std::string> &texts) {
    number(texts.size());
    for (const std::string &text : texts) this->text(text);
  }

  void refuse(const std::string &reason) {
    bytes_.assign({0});
    text(reason);
  }

  const Bytes &bytes() const { return bytes_; }

 private:
  Bytes bytes_;
};

WalletManager &manager() { return *WalletManagerFactory::getWalletManager(); }

[[noreturn]] void refuse(const std::string &reason) {
  throw Refusal{reason.empty() ? "the library does not say why" : reason};
}

/** For what the library has just said no to. */
[[noreturn]] void refuse(const Wallet &wallet) {
  int status = Wallet::Status_Ok;
  std::string reason;
  wallet.statusWithErrorString(status, reason);
  refuse(status == Wallet::Status_Ok ? "" : reason);
}

/** For functions that say it with the wallet's status only. The others do not all reset an old one. */
void check(const Wallet &wallet) {
  if (wallet.status() != Wallet::Status_Ok) refuse(wallet);
}

/** An open wallet, and what belongs to it. */
class Session final : public WalletListener {
 public:
  explicit Session(Wallet *wallet) : wallet_(wallet) { wallet->setListener(this); }

  Wallet &wallet() { return *wallet_; }

  uint64_t height() const { return height_; }

  uint64_t changes() const { return changes_; }

  /** The payment that waits for the user's word. There is one at a time: two could spend the same coins. */
  PendingTransaction &payment(uint64_t number) {
    if (!payment_ || number != payments_) throw Refusal{"bridge: there is no such payment any more"};
    return *payment_;
  }

  uint64_t keep(PendingTransaction *payment) {
    payment_ = payment;
    return ++payments_;
  }

  void drop() {
    if (payment_) wallet_->disposeTransaction(payment_);
    payment_ = nullptr;
  }

  /** False if the library could not save the wallet. Then it is still open. */
  bool close(bool save) {
    drop();
    return manager().closeWallet(wallet_, save);
  }

  /**
   * Making or sending a payment wakes the library's own refresh thread, whether somebody wants that or not. But a
   * wallet is not made for two threads. So the bridge does not go on before that thread has refreshed once and rests
   * again.
   */
  void waitForRefresh() {
    std::unique_lock<std::mutex> lock(mutex_);
    while (!isResting_.wait_for(lock, std::chrono::milliseconds(200), [this] { return hasRefreshed_; })) {
      lock.unlock();
      wallet_->refreshAsync();   // the library's signal got lost if its thread was not waiting for one yet
      lock.lock();
    }
    hasRefreshed_ = false;
  }

  // ---- What the library reports, from any of its threads
  void refreshed() override {
    if (std::this_thread::get_id() == refreshingThread_) return;   // Kotlin has asked for this one
    wallet_->pauseRefresh();
    const std::lock_guard<std::mutex> lock(mutex_);
    hasRefreshed_ = true;
    isResting_.notify_all();
  }
  void newBlock(uint64_t height) override { height_ = height; }
  void updated() override { ++changes_; }
  void moneySpent(const std::string &, uint64_t) override {}
  void moneyReceived(const std::string &, uint64_t) override {}
  void unconfirmedMoneyReceived(const std::string &, uint64_t) override {}

  /** Refreshes in this thread. */
  bool refresh(bool fromTheStart) {
    if (fromTheStart) height_ = 0;
    refreshingThread_ = std::this_thread::get_id();
    const bool isDone = fromTheStart ? wallet_->rescanBlockchain() : wallet_->refresh();
    refreshingThread_ = std::thread::id();
    return isDone;
  }

 private:
  Wallet *const wallet_;
  PendingTransaction *payment_ = nullptr;
  uint64_t payments_ = 0;
  std::atomic<uint64_t> height_{0};
  std::atomic<uint64_t> changes_{0};
  std::atomic<std::thread::id> refreshingThread_{};
  std::mutex mutex_;
  std::condition_variable isResting_;
  bool hasRefreshed_ = false;
};

// ---------------------------------------------------------------- functions without a wallet, or that open one

NetworkType network(Request &in) {
  const uint32_t number = in.index();
  if (number > STAGENET) throw Refusal{"bridge: there is no such network"};
  return static_cast<NetworkType>(number);
}

/** Gives Kotlin a wallet that the library has just opened, or closes it if something was wrong. */
void give(Wallet *wallet, Answer &out) {
  try {
    check(*wallet);
  } catch (const Refusal &) {
    manager().closeWallet(wallet, false);
    throw;
  }
  out.number(reinterpret_cast<uintptr_t>(new Session(wallet)));
}

void start(Session *, Request &in, Answer &) {
  const Text folder = in.text();   // the library keeps the rings of the payments there, for all wallets together
  if (setenv("HOME", static_cast<const std::string &>(folder).c_str(), 1) != 0) throw Refusal{"bridge: setenv failed"};
  WalletManagerFactory::setLogLevel(WalletManagerFactory::LogLevel_Silent);
}

void create(Session *, Request &in, Answer &out) {
  const NetworkType type = network(in);
  const Text path = in.text(), password = in.text();
  give(manager().createWallet(path, password, "English", type), out);
}

void restore(Session *, Request &in, Answer &out) {
  const NetworkType type = network(in);
  const Text path = in.text(), password = in.text(), words = in.text();
  const uint64_t height = in.number();
  give(manager().recoveryWallet(path, password, words, type, height), out);
}

void restoreFromKeys(Session *, Request &in, Answer &out) {
  const NetworkType type = network(in);
  const Text path = in.text(), password = in.text(), address = in.text(), viewKey = in.text(), spendKey = in.text();
  const uint64_t height = in.number();
  give(manager().createWalletFromKeys(path, password, "English", type, height, address, viewKey, spendKey), out);
}

void open(Session *, Request &in, Answer &out) {
  const NetworkType type = network(in);
  const Text path = in.text(), password = in.text();
  give(manager().openWallet(path, password, type), out);
}

void isPassword(Session *, Request &in, Answer &out) {
  const Text keysFile = in.text(), password = in.text();
  const bool withoutSpendKey = true;   // a wallet that can only watch has none
  out.number(manager().verifyWalletPassword(keysFile, password, withoutSpendKey));
}

// ---------------------------------------------------------------- the wallet's files and keys

void close(Session *session, Request &in, Answer &) {
  if (!session->close(in.flag())) refuse(session->wallet());
  delete session;
}

void save(Session *session, Request &, Answer &) {
  if (!session->wallet().store("")) refuse(session->wallet());
}

void setPassword(Session *session, Request &in, Answer &) {
  if (!session->wallet().setPassword(in.text())) refuse(session->wallet());
}

void isWatchOnly(Session *session, Request &, Answer &out) { out.number(session->wallet().watchOnly()); }

void words(Session *session, Request &, Answer &out) { out.text(Text(session->wallet().seed())); }

void viewKey(Session *session, Request &, Answer &out) { out.text(Text(session->wallet().secretViewKey())); }

void spendKey(Session *session, Request &, Answer &out) { out.text(Text(session->wallet().secretSpendKey())); }

// ---------------------------------------------------------------- the node

void setNode(Session *session, Request &in, Answer &) {
  Wallet &wallet = session->wallet();
  // Otherwise the library takes a restored wallet for a new one, and leaves out all blocks up to today's.
  wallet.setRecoveringFromSeed(true);
  if (!wallet.init(in.text())) refuse(wallet);
  wallet.setTrustedDaemon(in.flag());   // the library trusts everything on the same computer by itself
}

/** 0: not connected, 1: connected, 2: the node has other rules or another version. */
void connection(Session *session, Request &, Answer &out) { out.number(session->wallet().connected()); }

void nodeHeight(Session *session, Request &, Answer &out) { out.number(session->wallet().daemonBlockChainHeight()); }

void refresh(Session *session, Request &in, Answer &) {
  if (!session->refresh(in.flag())) refuse(session->wallet());
}

void height(Session *session, Request &, Answer &out) { out.number(session->wallet().blockChainHeight()); }

void changes(Session *session, Request &, Answer &out) { out.number(session->changes()); }

void restoreHeight(Session *session, Request &, Answer &out) {
  out.number(session->wallet().getRefreshFromBlockHeight());
}

void setRestoreHeight(Session *session, Request &in, Answer &) {
  session->wallet().setRefreshFromBlockHeight(in.number());
}

// ---------------------------------------------------------------- accounts and addresses

void balance(Session *session, Request &in, Answer &out) {
  const uint32_t account = in.index();
  out.number(session->wallet().balance(account));
  out.number(session->wallet().unlockedBalance(account));
}

void accounts(Session *session, Request &, Answer &out) { out.number(session->wallet().numSubaddressAccounts()); }

void addAccount(Session *session, Request &in, Answer &) { session->wallet().addSubaddressAccount(in.text()); }

void addresses(Session *session, Request &in, Answer &out) {
  out.number(session->wallet().numSubaddresses(in.index()));
}

void addAddress(Session *session, Request &in, Answer &) {
  const uint32_t account = in.index();
  session->wallet().addSubaddress(account, in.text());
}

void address(Session *session, Request &in, Answer &out) {
  const uint32_t account = in.index(), index = in.index();
  out.text(session->wallet().address(account, index));
}

void label(Session *session, Request &in, Answer &out) {
  const uint32_t account = in.index(), index = in.index();
  out.text(session->wallet().getSubaddressLabel(account, index));
  check(session->wallet());
}

void setLabel(Session *session, Request &in, Answer &) {
  const uint32_t account = in.index(), index = in.index();
  session->wallet().setSubaddressLabel(account, index, in.text());
  check(session->wallet());
}

// ---------------------------------------------------------------- the history

void history(Session *session, Request &, Answer &out) {
  TransactionHistory &history = *session->wallet().history();
  history.refresh();
  const std::vector<TransactionInfo *> all = history.getAll();
  out.number(all.size());
  for (const TransactionInfo *one : all) {
    out.text(one->hash());
    out.number(one->direction() == TransactionInfo::Direction_In);
    out.number(one->isPending());
    out.number(one->isFailed());
    out.number(one->isCoinbase());
    out.number(one->amount());
    out.number(one->fee());
    out.number(one->blockHeight());
    out.number(one->confirmations());
    out.number(one->unlockTime());
    out.number(static_cast<uint64_t>(one->timestamp()));
    out.text(one->description());
    out.text(one->paymentId());
    out.number(one->subaddrAccount());
    const std::set<uint32_t> indices = one->subaddrIndex();
    out.number(indices.size());
    for (const uint32_t index : indices) out.number(index);
    out.number(one->transfers().size());
    for (const TransactionInfo::Transfer &transfer : one->transfers()) {
      out.text(transfer.address);
      out.number(transfer.amount);
    }
  }
}

void setNote(Session *session, Request &in, Answer &) {
  const Text transaction = in.text(), note = in.text();
  if (!session->wallet().setUserNote(transaction, note)) throw Refusal{"this is not the ID of a transaction"};
}

// ---------------------------------------------------------------- payments

PendingTransaction::Priority priority(Request &in) {
  const uint32_t number = in.index();
  if (number >= PendingTransaction::Priority_Last) throw Refusal{"bridge: there is no such priority"};
  return static_cast<PendingTransaction::Priority>(number);
}

void estimateFee(Session *session, Request &in, Answer &out) {
  const PendingTransaction::Priority priority = ::priority(in);
  std::vector<std::pair<std::string, uint64_t>> targets;
  for (uint64_t left = in.number(); left > 0; --left) {
    const Text address = in.text();
    targets.emplace_back(address, in.number());
  }
  out.number(session->wallet().estimateTransactionFee(targets, priority));
}

void pay(Session *session, Request &in, Answer &out) {
  const PendingTransaction::Priority priority = ::priority(in);
  const uint32_t account = in.index();
  const bool isAll = in.flag();   // send everything that the account has; the amount does not count then
  std::vector<std::string> targets;
  std::vector<uint64_t> amounts;
  for (uint64_t left = in.number(); left > 0; --left) {
    targets.push_back(in.text());
    amounts.push_back(in.number());
  }
  session->drop();
  PendingTransaction *payment = session->wallet().createTransactionMultDest(
      targets, "", isAll ? optional<std::vector<uint64_t>>() : optional<std::vector<uint64_t>>(amounts), 0, priority,
      account);
  out.number(session->keep(payment));
  session->waitForRefresh();
  if (payment->status() != PendingTransaction::Status_Ok) {
    const std::string reason = payment->errorString();
    session->drop();
    refuse(reason);
  }
  out.number(payment->amount());
  out.number(payment->fee());
  out.texts(payment->txid());
}

/** A payment can consist of several transactions. If one fails, those before it are on their way. */
void send(Session *session, Request &in, Answer &out) {
  PendingTransaction &payment = session->payment(in.number());
  payment.commit();   // after a second try, it still says no because of the first
  session->waitForRefresh();
  const std::vector<std::string> left = payment.txid();
  out.texts(left);
  out.text(left.empty() ? "" : payment.errorString());
  if (left.empty()) session->drop();
}

void drop(Session *session, Request &in, Answer &) {
  session->payment(in.number());
  session->drop();
}

// ---------------------------------------------------------------- proofs and signatures

void giveProof(Session *session, std::string &&proof, Answer &out) {
  const Text text(std::move(proof));
  if (static_cast<const std::string &>(text).empty()) refuse(session->wallet());
  out.text(text);
}

void transactionKey(Session *session, Request &in, Answer &out) {
  giveProof(session, session->wallet().getTxKey(in.text()), out);
}

void checkTransactionKey(Session *session, Request &in, Answer &out) {
  const Text transaction = in.text(), key = in.text(), address = in.text();
  uint64_t received = 0, confirmations = 0;
  bool isWaiting = false;
  if (!session->wallet().checkTxKey(transaction, key, address, received, isWaiting, confirmations)) {
    refuse(session->wallet());
  }
  out.number(received);
  out.number(isWaiting);
  out.number(confirmations);
}

void transactionProof(Session *session, Request &in, Answer &out) {
  const Text transaction = in.text(), address = in.text(), message = in.text();
  giveProof(session, session->wallet().getTxProof(transaction, address, message), out);
}

void checkTransactionProof(Session *session, Request &in, Answer &out) {
  const Text transaction = in.text(), address = in.text(), message = in.text(), proof = in.text();
  uint64_t received = 0, confirmations = 0;
  bool isGood = false, isWaiting = false;
  if (!session->wallet().checkTxProof(transaction, address, message, proof, isGood, received, isWaiting,
                                      confirmations)) {
    refuse(session->wallet());
  }
  out.number(isGood);
  out.number(received);
  out.number(isWaiting);
  out.number(confirmations);
}

void spendProof(Session *session, Request &in, Answer &out) {
  const Text transaction = in.text(), message = in.text();
  giveProof(session, session->wallet().getSpendProof(transaction, message), out);
}

void checkSpendProof(Session *session, Request &in, Answer &out) {
  const Text transaction = in.text(), message = in.text(), proof = in.text();
  bool isGood = false;
  if (!session->wallet().checkSpendProof(transaction, message, proof, isGood)) refuse(session->wallet());
  out.number(isGood);
}

void reserveProof(Session *session, Request &in, Answer &out) {
  const bool isAll = in.flag();
  const uint32_t account = in.index();
  const uint64_t amount = in.number();
  giveProof(session, session->wallet().getReserveProof(isAll, account, amount, in.text()), out);
}

void checkReserveProof(Session *session, Request &in, Answer &out) {
  const Text address = in.text(), message = in.text(), proof = in.text();
  bool isGood = false;
  uint64_t total = 0, spent = 0;
  if (!session->wallet().checkReserveProof(address, message, proof, isGood, total, spent)) refuse(session->wallet());
  out.number(isGood);
  out.number(total);
  out.number(spent);
}

void sign(Session *session, Request &in, Answer &out) {
  const Text message = in.text(), address = in.text();
  giveProof(session, session->wallet().signMessage(message, address), out);
}

void isSignature(Session *session, Request &in, Answer &out) {
  const Text message = in.text(), address = in.text(), signature = in.text();
  out.number(session->wallet().verifySignedMessage(message, address, signature));
}

// ---------------------------------------------------------------- the table

struct Function {
  const char *name;
  bool needsWallet;
  void (*run)(Session *, Request &, Answer &);
};

void functions(Session *, Request &, Answer &);

/** The order is that of the enum class Function in Native.kt, which compares the names when it loads the library. */
const Function FUNCTIONS[] = {
    {"FUNCTIONS", false, functions},
    {"START", false, start},
    {"CREATE", false, create},
    {"RESTORE", false, restore},
    {"RESTORE_FROM_KEYS", false, restoreFromKeys},
    {"OPEN", false, open},
    {"IS_PASSWORD", false, isPassword},
    {"CLOSE", true, close},
    {"SAVE", true, save},
    {"SET_PASSWORD", true, setPassword},
    {"IS_WATCH_ONLY", true, isWatchOnly},
    {"WORDS", true, words},
    {"VIEW_KEY", true, viewKey},
    {"SPEND_KEY", true, spendKey},
    {"SET_NODE", true, setNode},
    {"CONNECTION", true, connection},
    {"NODE_HEIGHT", true, nodeHeight},
    {"REFRESH", true, refresh},
    {"HEIGHT", true, height},
    {"CHANGES", true, changes},
    {"RESTORE_HEIGHT", true, restoreHeight},
    {"SET_RESTORE_HEIGHT", true, setRestoreHeight},
    {"BALANCE", true, balance},
    {"ACCOUNTS", true, accounts},
    {"ADD_ACCOUNT", true, addAccount},
    {"ADDRESSES", true, addresses},
    {"ADD_ADDRESS", true, addAddress},
    {"ADDRESS", true, address},
    {"LABEL", true, label},
    {"SET_LABEL", true, setLabel},
    {"HISTORY", true, history},
    {"SET_NOTE", true, setNote},
    {"ESTIMATE_FEE", true, estimateFee},
    {"PAY", true, pay},
    {"SEND", true, send},
    {"DROP", true, drop},
    {"TRANSACTION_KEY", true, transactionKey},
    {"CHECK_TRANSACTION_KEY", true, checkTransactionKey},
    {"TRANSACTION_PROOF", true, transactionProof},
    {"CHECK_TRANSACTION_PROOF", true, checkTransactionProof},
    {"SPEND_PROOF", true, spendProof},
    {"CHECK_SPEND_PROOF", true, checkSpendProof},
    {"RESERVE_PROOF", true, reserveProof},
    {"CHECK_RESERVE_PROOF", true, checkReserveProof},
    {"SIGN", true, sign},
    {"IS_SIGNATURE", true, isSignature},
};

void functions(Session *, Request &, Answer &out) {
  out.number(std::size(FUNCTIONS));
  for (const Function &function : FUNCTIONS) out.text(function.name);
}

// ---------------------------------------------------------------- what Kotlin calls

void run(jint number, jlong wallet, const Bytes &request, Answer &out) {
  try {
    if (number < 0 || static_cast<size_t>(number) >= std::size(FUNCTIONS)) {
      throw Refusal{"bridge: there is no such function"};
    }
    const Function &function = FUNCTIONS[number];
    if (function.needsWallet != (wallet != 0)) throw Refusal{"bridge: a wallet is missing, or one too many"};
    Request in(request);
    function.run(reinterpret_cast<Session *>(static_cast<uintptr_t>(wallet)), in, out);
    in.end();
  } catch (const Refusal &refusal) {
    out.refuse(refusal.reason);
  } catch (const std::exception &exception) {
    out.refuse(exception.what());
  } catch (...) {
    out.refuse("bridge: something that is no exception was thrown");
  }
}

/** Null if there is not enough memory for the answer. */
jbyteArray JNICALL call(JNIEnv *env, jobject, jint function, jlong wallet, jbyteArray request) {
  try {
    Bytes in(static_cast<size_t>(env->GetArrayLength(request)));
    env->GetByteArrayRegion(request, 0, static_cast<jsize>(in.size()), reinterpret_cast<jbyte *>(in.data()));
    Answer out;
    run(function, wallet, in, out);
    const jsize size = static_cast<jsize>(out.bytes().size());
    const jbyteArray answer = env->NewByteArray(size);
    if (answer) env->SetByteArrayRegion(answer, 0, size, reinterpret_cast<const jbyte *>(out.bytes().data()));
    return answer;
  } catch (...) {
    return nullptr;
  }
}

void JNICALL stop(JNIEnv *, jobject, jlong wallet) {
  reinterpret_cast<Session *>(static_cast<uintptr_t>(wallet))->wallet().stop();
}

jlong JNICALL heightOf(JNIEnv *, jobject, jlong wallet) {
  return static_cast<jlong>(reinterpret_cast<Session *>(static_cast<uintptr_t>(wallet))->height());
}

}   // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *machine, void *) {
  void *env = nullptr;
  if (machine->GetEnv(&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  const jclass native = static_cast<JNIEnv *>(env)->FindClass("cash/ombre/wallet/bridge/Native");
  if (!native) return JNI_ERR;
  const JNINativeMethod methods[] = {
      {const_cast<char *>("call"), const_cast<char *>("(IJ[B)[B"), reinterpret_cast<void *>(call)},
      {const_cast<char *>("stop"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(stop)},
      {const_cast<char *>("height"), const_cast<char *>("(J)J"), reinterpret_cast<void *>(heightOf)},
  };
  const jint count = static_cast<jint>(std::size(methods));
  return static_cast<JNIEnv *>(env)->RegisterNatives(native, methods, count) == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
