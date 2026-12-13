// Runs the production answer-upload loop with fake HTTP and a held backup poll.
// The runner inserts putDescription() from ICE.cpp at PUT_DESCRIPTION below.
#include "net/ICE/RendezvousFailover.hpp"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <functional>

#define LOGGERICE(...) ((void)0)
#define LOGGERICEWIRE(...) ((void)0)
struct juice_agent {};
struct ICEConnect {
    std::atomic_bool endConnect{false}, remoteDescriptionWasLocal{false};
    std::atomic_bool remoteDescriptionSet{true}, rendezvousEscalated{false};
    bool current = true;
    char sdp[64] = "local-description-for-test";
    int sdplen = 26;
    bool isCurrentAgent(juice_agent *, uint64_t = 0) { return current; }
    uint64_t currentAgentGeneration() { return 1; }
    void beginRendezvous() {}
};
ICEConnect connection;
ICEConnect *connections[] = {&connection};
ICEConnect *iceConnectionAt(int allindex) { return connections[allindex]; }
int restartCalls = 0, requests = 0, failures = 0;
std::vector<int> retryDelays;
bool requestReachedServer = false;
bool restartRejectedNegotiation(ICEConnect *con, juice_agent *, uint64_t, int, const char *) {
    ++restartCalls;
    con->endConnect = true;
    return true;
}
struct CreateAgentData {
    char bytes[64]{};
    CreateAgentData(std::string_view, bool, const char *, int) {}
    const char *data() const { return bytes; }
    int size() const { return sizeof(bytes); }
};
struct BackDescription { uint32_t was; char description[1]; };
constexpr int givefirst = 0;
constexpr int maxconnectionunused = 86400;
std::string_view description = "/description";
uint32_t getConnectTime(int) { return 0; }
void setConnectTime(int, time_t) {}
bool waitForAttempt(ICEConnect *con, juice_agent *, uint64_t, const RendezvousAttempt &attempt, int seconds) {
    retryDelays.push_back(seconds);
    return !con->endConnect.load() && !attempt.isSuperseded();
}
RendezvousAttemptResult stoppedAttempt(const RendezvousAttempt &attempt) {
    return attempt.isSuperseded() ? RendezvousAttemptResult::Lost : RendezvousAttemptResult::Failed;
}
bool applyRemoteDescription(int, juice_agent *, uint64_t, const char *, bool) { return true; }
bool *rendezvousLongPollOptions(ICEConnect *, const RendezvousEndpoint &,
                                const RendezvousAttempt *, bool *requestSent) {
    return requestSent;
}
std::function<std::pair<std::vector<char>, int>()> response;
struct ContextHTTPS {
    static ContextHTTPS &getContext() { static ContextHTTPS context; return context; }
    std::pair<std::vector<char>, int> putRequest(
            std::string_view, uint16_t, std::string_view, std::span<const char>, std::string_view, bool *requestSent) {
        ++requests;
        auto result = response();
        *requestSent = requestReachedServer;
        return result;
    }
};

/* PUT_DESCRIPTION */

void check(bool condition, const char *what) {
    if (!condition) {
        std::fprintf(stderr, "FAIL: %s\n", what);
        ++failures;
    }
}
void reset(int code, bool empty = false) {
    connection.endConnect = false;
    connection.remoteDescriptionWasLocal = false;
    connection.remoteDescriptionSet = true;
    connection.rendezvousEscalated = false;
    connection.current = true;
    restartCalls = requests = 0;
    retryDelays.clear();
    requestReachedServer = false;
    response = [=] {
        return std::pair{code == 200 && !empty ? std::vector<char>(64) : std::vector<char>{}, code};
    };
}
juice_agent agent;
const RendezvousEndpoint endpoint{"accepted-offer-server", 6789, true};

void testRejectedAnswerStopsHeldBackup() {
    reset(400);
    std::atomic<int64_t> clock{0};
    std::atomic_bool backupStarted{false}, backupStopped{false};
    const auto outcome = raceRendezvous(2, true,
        [&](size_t index, RendezvousAttempt &attempt) {
            if (index == 0) {
                while (!backupStarted.load()) std::this_thread::yield();
                return putDescription(0, &agent, "long-enough-label", 1, endpoint, attempt);
            }
            backupStarted = true;
            while (!attempt.isSuperseded())
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            backupStopped = true;
            return RendezvousAttemptResult::Lost;
        }, [&] { return !connection.endConnect.load() && clock.load() < 120000; },
        [&] { return clock.load(); },
        [&] { clock += 250; std::this_thread::sleep_for(std::chrono::milliseconds(1)); }, [] {});
    check(restartCalls == 1 && requests == 1, "rejected answer restarts immediately");
    check(connection.rendezvousEscalated && connection.endConnect,
          "rejected answer preserves escalation for the replacement agent");
    check(!outcome.winner && backupStopped, "rejected answer cancels and joins the held backup");
    check(clock < 120000, "rejected answer does not wait for the backup poll deadline");
}

void testOfferRejectionCanFailOver() {
    reset(400);
    RendezvousAttempt attempt;
    const auto result = putDescription(0, &agent, "long-enough-label", 0, endpoint, attempt);
    check(result == RendezvousAttemptResult::Failed && restartCalls == 0 && !connection.endConnect,
          "rejected offer leaves other servers in the same negotiation");
}

void testAnswerRetryAndSuccess() {
    for (const int code : {-1, 500, 200}) {
        reset(code, true);
        RendezvousAttempt attempt;
        const auto result = putDescription(0, &agent, "long-enough-label", 1, endpoint, attempt);
        check(result == RendezvousAttemptResult::Failed && requests == 3 && restartCalls == 1 &&
                  connection.rendezvousEscalated,
              "transport failures and empty answers retain the three-try restart");
        const int expectedDelay = code == 200 ? 1 : 5;
        check(retryDelays == std::vector<int>({expectedDelay, expectedDelay}),
              "answer-side retry cadence is unchanged");
    }
    reset(200);
    RendezvousAttempt attempt;
    const auto result = putDescription(0, &agent, "long-enough-label", 1, endpoint, attempt);
    check(result == RendezvousAttemptResult::Won && requests == 1 && restartCalls == 0 &&
              !connection.rendezvousEscalated,
          "healthy answer completes without restarting");
}

void testLateRejectionCannotRestartStoppedAttempt() {
    for (int stop = 0; stop < 3; ++stop) {
        reset(400);
        RendezvousAttempt attempt;
        response = [&] {
            if (stop == 0) attempt.superseded->store(true);
            if (stop == 1) connection.endConnect = true;
            if (stop == 2) connection.current = false;
            return std::pair{std::vector<char>{}, 400};
        };
        putDescription(0, &agent, "long-enough-label", 1, endpoint, attempt);
        check(restartCalls == 0 && !connection.rendezvousEscalated,
              "late HTTP rejection cannot restart a cancelled or stale attempt");
    }
}

void testOfferBackoffAndRecovery() {
    reset(-1);
    // Eight hours of failures at one endpoint without waiting in real time.
    int elapsed = 0;
    int firstRecoveredRequest = 0;
    auto failures = response;
    response = [&] {
        if (requests > 1) elapsed += retryDelays.back();
        if (elapsed < 8 * 60 * 60) return failures();
        if (!firstRecoveredRequest) firstRecoveredRequest = requests;
        if (requests == firstRecoveredRequest) {
            // Negative result after the request was sent may be a held poll.
            requestReachedServer = true;
            return failures();
        }
        requestReachedServer = false;
        if (requests == firstRecoveredRequest + 1) return failures();
        return std::pair{std::vector<char>(64), 200};
    };
    RendezvousAttempt attempt;
    const auto result = putDescription(0, &agent, "long-enough-label", 0, endpoint, attempt);
    check(result == RendezvousAttemptResult::Won && restartCalls == 0,
          "offer resumes after prolonged transport outage");
    check(retryDelays.size() > 5 &&
          std::vector<int>(retryDelays.begin(), retryDelays.begin() + 5) ==
              std::vector<int>({5, 5, 10, 20, 30}),
          "initial cadence is retained; recurring transport failures are capped");
    check(requests < 1000, "eight-hour outage avoids repeated five-second requests");
    check(retryDelays[retryDelays.size() - 2] == 5 && retryDelays.back() == 5,
          "a held response failure does not back off and clears the streak");
}

int main() {
    testRejectedAnswerStopsHeldBackup();
    testOfferRejectionCanFailOver();
    testAnswerRetryAndSuccess();
    testLateRejectionCannotRestartStoppedAttempt();
    testOfferBackoffAndRecovery();
    if (failures) return EXIT_FAILURE;
    std::puts("rendezvous description upload: all checks passed");
    return EXIT_SUCCESS;
}
