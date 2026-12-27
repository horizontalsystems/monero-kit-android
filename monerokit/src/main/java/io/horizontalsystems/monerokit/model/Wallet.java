/*
 * Copyright (c) 2017 m2049r
 *
 * Modifications Copyright (c) 2025 Horizontal Systems <hello@horizontalsystems.io>
 * (package renamed from com.m2049r.xmrwallet to io.horizontalsystems.monerokit)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.horizontalsystems.monerokit.model;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import io.horizontalsystems.monerokit.data.Subaddress;
import io.horizontalsystems.monerokit.data.TxData;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.Value;
import timber.log.Timber;

public class Wallet {
    final static public long SWEEP_ALL = Long.MAX_VALUE;

    static {
        System.loadLibrary("monerujo");
    }

    static public class Status {
        Status(int status, String errorString) {
            this.status = StatusEnum.values()[status];
            this.errorString = errorString;
        }

        public Status() {
            this.status = StatusEnum.Status_Ok;
            this.errorString = "";
        }

        final private StatusEnum status;
        final private String errorString;
        @Nullable
        private ConnectionStatus connectionStatus; // optional

        public StatusEnum getStatus() {
            return status;
        }

        public String getErrorString() {
            return errorString;
        }

        public void setConnectionStatus(@Nullable ConnectionStatus connectionStatus) {
            this.connectionStatus = connectionStatus;
        }

        @Nullable
        public ConnectionStatus getConnectionStatus() {
            return connectionStatus;
        }

        public boolean isOk() {
            boolean statusOk = (getStatus() == StatusEnum.Status_Ok) ||
                    "no tx keys found for this txid".equals(getErrorString());
            return statusOk && ((getConnectionStatus() == null) || (getConnectionStatus() == ConnectionStatus.ConnectionStatus_Connected));
        }

        @Override
        @NonNull
        public String toString() {
            return "Wallet.Status: " + status + "/" + errorString + "/" + connectionStatus;
        }
    }

    private int accountIndex = 0;

    public int getAccountIndex() {
        return accountIndex;
    }

    public void setAccountIndex(int accountIndex) {
        Timber.d("setAccountIndex(%d)", accountIndex);
        this.accountIndex = accountIndex;
        getHistory().setAccountFor(this);
    }

    public String getName() {
        return new File(getPath()).getName();
    }

    private long handle = 0;
    private long listenerHandle = 0;

    Wallet(long handle) {
        this.handle = handle;
    }

    Wallet(long handle, int accountIndex) {
        this.handle = handle;
        this.accountIndex = accountIndex;
    }

    @RequiredArgsConstructor
    @Getter
    public enum Device {
        Undefined(0, 0),
        Software(50, 200),
        Ledger(5, 20),
        Trezor(5, 20),
        Sidekick(5, 20);
        private final int accountLookahead;
        private final int subaddressLookahead;
    }

    public enum StatusEnum {
        Status_Ok, Status_Error, Status_Critical
    }

    public enum ConnectionStatus {
        ConnectionStatus_Disconnected, ConnectionStatus_Connected, ConnectionStatus_WrongVersion
    }

    public native String getSeed(String offset);

    public native String getSeedLanguage();

    public native void setSeedLanguage(String language);

    public Status getStatus() {
        return statusWithErrorString();
    }

    public Status getFullStatus() {
        Status walletStatus = statusWithErrorString();
        walletStatus.setConnectionStatus(getConnectionStatus());
        return walletStatus;
    }

    private native Status statusWithErrorString();

    public native synchronized boolean setPassword(String password);

    public String getAddress() {
        return getAddress(accountIndex);
    }

    public String getAddress(int accountIndex) {
        return getAddressJ(accountIndex, 0);
    }

    public String getSubaddress(int addressIndex) {
        return getAddressJ(accountIndex, addressIndex);
    }

    public String getSubaddress(int accountIndex, int addressIndex) {
        return getAddressJ(accountIndex, addressIndex);
    }

    private native String getAddressJ(int accountIndex, int addressIndex);

    public Subaddress getSubaddressObject(int accountIndex, int subAddressIndex) {
        return new Subaddress(accountIndex, subAddressIndex, getSubaddress(accountIndex, subAddressIndex), getSubaddressLabel(accountIndex, subAddressIndex));
    }

    public Subaddress getSubaddressObject(int subAddressIndex) {
        return getSubaddressObjectFor(accountIndex, subAddressIndex);
    }

    public Subaddress getSubaddressObjectFor(int accountIndex, int subAddressIndex) {
        Subaddress subaddress = getSubaddressObject(accountIndex, subAddressIndex);
        long amount = 0;
        long txsCount = 0;
        for (TransactionInfo info : getHistory().getAll()) {
            if ((info.accountIndex == accountIndex) && (info.addressIndex == subAddressIndex) && (info.direction == TransactionInfo.Direction.Direction_In)) {
                amount += info.amount;
                txsCount++;
            }
        }
        subaddress.setAmount(amount);
        subaddress.setTxsCount(txsCount);
        return subaddress;
    }

    public native String getPath();

    public NetworkType getNetworkType() {
        return NetworkType.fromInteger(nettype());
    }

    public native int nettype();

//TODO virtual void hardForkInfo(uint8_t &version, uint64_t &earliest_height) const = 0;
//TODO virtual bool useForkRules(uint8_t version, int64_t early_blocks) const = 0;

    public native String getIntegratedAddress(String payment_id);

    public native String getSecretViewKey();

    public native String getSecretSpendKey();

    public native String getPublicViewKey();

    public native String getPublicSpendKey();

    public boolean store() {
        return store("");
    }

    public native synchronized boolean store(String path);

    /**
     * Thread-safe store: serializes against the background refresh thread inside the
     * native layer, so it is safe to call from any thread (e.g. on stop or after a
     * send) without racing refresh. Use this instead of {@link #store()} from any
     * thread other than the refresh callback.
     */
    public boolean storeBlocking() {
        return storeBlocking("");
    }

    // NOT synchronized: mutual exclusion with refresh (and with the refresh
    // callback's store()) is enforced natively by m_refreshMutex2. Adding the Java
    // object monitor here would invert lock order against store() — which IS
    // synchronized and is called from the refresh callback while that callback
    // holds m_refreshMutex2 — and deadlock.
    public native boolean storeBlocking(String path);

    public boolean close() {
        disposePendingTransaction();
        return WalletManager.getInstance().close(this);
    }

    public native String getFilename();

    //    virtual std::string keysFilename() const = 0;
    public boolean init(long upper_transaction_size_limit) {
        return init(upper_transaction_size_limit, "");
    }

    public boolean init(long upper_transaction_size_limit, String proxy_address) {
        return initJ(WalletManager.getInstance().getDaemonAddress(), upper_transaction_size_limit, WalletManager.getInstance().getDaemonUsername(), WalletManager.getInstance().getDaemonPassword(), proxy_address);
    }

    private native boolean initJ(String daemon_address, long upper_transaction_size_limit, String daemon_username, String daemon_password, String proxy_address);

//    virtual bool createWatchOnly(const std::string &path, const std::string &password, const std::string &language) const = 0;
//    virtual void setRefreshFromBlockHeight(uint64_t refresh_from_block_height) = 0;

    public native void setRestoreHeight(long height);

    public native long getRestoreHeight();

    //    virtual void setRecoveringFromSeed(bool recoveringFromSeed) = 0;
//    virtual bool connectToDaemon() = 0;

    private static final int CONNECTION_TIMEOUT_MS = 15000;

    public ConnectionStatus getConnectionStatus() {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<ConnectionStatus> future = executor.submit(() -> {
                int s = getConnectionStatusJ();
                return ConnectionStatus.values()[s];
            });

            try {
                return future.get(CONNECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                Timber.w("Connection status check timed out after %d ms", CONNECTION_TIMEOUT_MS);
                future.cancel(true);
                return ConnectionStatus.ConnectionStatus_Disconnected;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Timber.w("Connection status check interrupted");
                return ConnectionStatus.ConnectionStatus_Disconnected;
            } catch (ExecutionException e) {
                Timber.e(e.getCause(), "Error checking connection status");
                return ConnectionStatus.ConnectionStatus_Disconnected;
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private native int getConnectionStatusJ();

    public native void setTrustedDaemon(boolean isTrusted);

    public native boolean trustedDaemon();

    public native boolean setProxy(String address);

    public long getBalance() {
        return getBalance(accountIndex);
    }

    public native long getBalance(int accountIndex);

    public native long getBalanceAll();

    public long getUnlockedBalance() {
        return getUnlockedBalance(accountIndex);
    }

    public native long getUnlockedBalanceAll();

    public native long getUnlockedBalance(int accountIndex);

    public native boolean isWatchOnly();

    public native long getBlockChainHeight();

    public native long getApproximateBlockChainHeight();

    public native long getDaemonBlockChainHeight();

    public native long getDaemonBlockChainTargetHeight();

    boolean synced = false;

    public boolean isSynchronized() {
        return synced;
    }

    public void setSynchronized() {
        this.synced = true;
    }

    public static native String getDisplayAmount(long amount);

    public static native long getAmountFromString(String amount);

    public static native long getAmountFromDouble(double amount);

    public static native String generatePaymentId();

    public static native boolean isPaymentIdValid(String payment_id);

    public static boolean isAddressValid(String address) {
        return isAddressValid(address, WalletManager.getInstance().getNetworkType().getValue());
    }

    public static String isPrivateViewKeyValid(String secret_key, String address) {
        return isKeyValid(secret_key, address, true, WalletManager.getInstance().getNetworkType().getValue());
    }

    public static String isPrivateSpendKeyValid(String secret_key, String address) {
        return isKeyValid(secret_key, address, false, WalletManager.getInstance().getNetworkType().getValue());
    }

    public static native boolean isAddressValid(String address, int networkType);

    public static native String isKeyValid(String secret_key, String address, boolean is_view_key, int networkType);

    public static native String getPaymentIdFromAddress(String address, int networkType);

    public static native long getMaximumAllowedAmount();

    /**
     * Interrupts the in-flight refresh() loop (sets native m_run=false) so it
     * releases the refresh lock promptly. Unlike {@link #pauseRefresh()}, this
     * aborts the current iteration rather than only preventing the next one.
     * refresh() re-enables itself on the next {@link #startRefresh()}.
     */
    public native void stopSync();

    /**
     * Makes the daemon request in flight fail and return, and every later one fail at once,
     * until {@link #init(long, String)} gives the wallet a daemon again. It takes no lock in
     * the native layer, so it gets through while a request the daemon never answers holds
     * the ones init() and close() wait for.
     *
     * NOT synchronized, for the same reason. The caller keeps the wallet from being closed
     * while this runs.
     *
     * @return false when the wallet's connection cannot be interrupted.
     */
    public native boolean interruptDaemon();

    public native void startRefresh();

    public native void pauseRefresh();

    public native boolean refresh();

    public native void refreshAsync();

    public native void rescanBlockchainAsyncJ();

    public void rescanBlockchainAsync() {
        synced = false;
        rescanBlockchainAsyncJ();
    }

//TODO virtual void setAutoRefreshInterval(int millis) = 0;
//TODO virtual int autoRefreshInterval() const = 0;


    private PendingTransaction pendingTransaction = null;

    public PendingTransaction getPendingTransaction() {
        return pendingTransaction;
    }

    public void disposePendingTransaction() {
        if (pendingTransaction != null) {
            disposeTransaction(pendingTransaction);
            pendingTransaction = null;
        }
    }

    private native long createTransactionMultDest(String[] destinations, String payment_id, long[] amounts, int mixin_count, int priority, int accountIndex, int[] subaddresses);

    public PendingTransaction createTransaction(TxData txData) {
        final String[] selectedKeyImages = txData.getSelectedKeyImages();
        if (selectedKeyImages == null) return createTransactionInternal(txData);

        // wallet2 has no per-input selection API, so restrict its input choice to the
        // selected outputs by freezing every other spendable output for the duration
        // of transaction creation; outputs frozen before this call stay frozen
        final Set<String> selected = new HashSet<>(Arrays.asList(selectedKeyImages));
        final List<String> temporarilyFrozen = new ArrayList<>();
        try {
            for (CoinsInfo coin : getCoinsInfos(txData.getAccountIndex(), true)) {
                if (coin.isSpendable() && !coin.isFrozen() && coin.isKeyImageKnown()
                        && !selected.contains(coin.getKeyImage())) {
                    if (getCoins().setFrozenByKeyImage(coin.getKeyImage())) {
                        temporarilyFrozen.add(coin.getKeyImage());
                    }
                }
            }
            return createTransactionInternal(txData);
        } finally {
            for (String keyImage : temporarilyFrozen) {
                getCoins().thawByKeyImage(keyImage);
            }
        }
    }

    private PendingTransaction createTransactionInternal(TxData txData) {
        disposePendingTransaction();
        int _priority = txData.priority.getValue();
        final boolean sweepAll = txData.getAmount() == SWEEP_ALL;
        Timber.d("TxData: %s", txData);
        long txHandle = (sweepAll ? createSweepTransaction(txData.getDestination(), "", txData.mixin, _priority, txData.getAccountIndex()) :
                createTransactionMultDest(txData.getDestinations(), "", txData.getAmounts(), txData.mixin, _priority, txData.getAccountIndex(), txData.getSubaddresses()));
        pendingTransaction = new PendingTransaction(txHandle);
        pendingTransaction.setPocketChange(txData.getPocketChangeAmount());
        return pendingTransaction;
    }

    // the kit freezes outputs only transiently (see createTransaction), so any output
    // still frozen on wallet open is a leftover from a run that died mid-transaction
    public void thawAllCoins() {
        for (CoinsInfo coin : getCoinsInfos(TransactionHistory.ALL_ACCOUNTS, true)) {
            if (coin.isFrozen() && coin.isKeyImageKnown()) {
                getCoins().thawByKeyImage(coin.getKeyImage());
            }
        }
    }

    private native long createTransactionJ(String dst_addr, String payment_id, long amount, int mixin_count, int priority, int accountIndex);

    private native long createSweepTransaction(String dst_addr, String payment_id, int mixin_count, int priority, int accountIndex);


    public PendingTransaction createSweepUnmixableTransaction() {
        disposePendingTransaction();
        long txHandle = createSweepUnmixableTransactionJ();
        pendingTransaction = new PendingTransaction(txHandle);
        return pendingTransaction;
    }

    private native long createSweepUnmixableTransactionJ();

//virtual UnsignedTransaction * loadUnsignedTx(const std::string &unsigned_filename) = 0;
//virtual bool submitTransaction(const std::string &fileName) = 0;

    public native void disposeTransaction(PendingTransaction pendingTransaction);

    // What a watch-only wallet and the wallet that holds its spend key pass each other, as
    // files. Each answers whether it was done; getStatus() has the reason when it was not.

    /** Every output the wallet knows, or only those whose key image it lacks. */
    public native boolean exportOutputs(String fileName, boolean all);

    public native boolean importOutputs(String fileName);

    /** Needs the spend key. */
    public native boolean exportKeyImages(String fileName, boolean all);

    /** Asks the daemon which of the key images are spent, and only a trusted daemon. */
    public native boolean importKeyImages(String fileName);

    /** Hands the transactions of a signed file to the daemon, and takes their key images. */
    public native boolean submitTransaction(String fileName);

    /**
     * Signs the transactions of the file a watch-only wallet committed its transfer to.
     * Needs the spend key.
     *
     * @return null when signed, else why not.
     */
    @Nullable
    public String signUnsignedTx(String unsignedFileName, String signedFileName) {
        return signUnsignedTxJ(unsignedFileName, signedFileName);
    }

    @Nullable
    private native String signUnsignedTxJ(String unsignedFileName, String signedFileName);

    public long estimateTransactionFee(TxData txData) {
        return estimateTransactionFee(txData.getDestinations(), txData.getAmounts(), txData.priority.getValue());
    }

    private native long estimateTransactionFee(String[] destinations, long[] amounts, int priority);

    //virtual bool exportKeyImages(const std::string &filename) = 0;
//virtual bool importKeyImages(const std::string &filename) = 0;


//virtual TransactionHistory * history() const = 0;

    private TransactionHistory history = null;

    public TransactionHistory getHistory() {
        if (history == null) {
            history = new TransactionHistory(getHistoryJ(), TransactionHistory.ALL_ACCOUNTS);
        }
        return history;
    }

    private native long getHistoryJ();

    public void refreshHistory() {
        getHistory().refreshWithNotes(this);
    }

//virtual AddressBook * addressBook() const = 0;

    public List<CoinsInfo> getCoinsInfos(boolean unspentOnly) {
        return getCoins().getAll(accountIndex, unspentOnly);
    }

    // accountIndex < 0 means all accounts
    public List<CoinsInfo> getCoinsInfos(int accountIndex, boolean unspentOnly) {
        return getCoins().getAll(accountIndex, unspentOnly);
    }

    private Coins coins = null;

    // One Coins per wallet: it is what the coin calls are serialized on. Not the wallet's own
    // monitor, which store() holds while it saves
    private final Object coinsLock = new Object();

    private Coins getCoins() {
        synchronized (coinsLock) {
            if (coins == null) {
                coins = new Coins(getCoinsJ());
            }
            return coins;
        }
    }

    private native long getCoinsJ();

//virtual void setListener(WalletListener *) = 0;

    private native long setListenerJ(WalletListener listener);

    public void setListener(WalletListener listener) {
        this.listenerHandle = setListenerJ(listener);
    }

    public native int getDefaultMixin();

    public native void setDefaultMixin(int mixin);

    public native boolean setUserNote(String txid, String note);

    public native String getUserNote(String txid);

    public native String getTxKey(String txid);

//virtual std::string signMessage(const std::string &message) = 0;
//virtual bool verifySignedMessage(const std::string &message, const std::string &addres, const std::string &signature) const = 0;

//virtual bool parse_uri(const std::string &uri, std::string &address, std::string &payment_id, uint64_t &tvAmount, std::string &tx_description, std::string &recipient_name, std::vector<std::string> &unknown_parameters, std::string &error) = 0;
//virtual bool rescanSpent() = 0;

    private static final String NEW_ACCOUNT_NAME = "Untitled account"; // src/wallet/wallet2.cpp:941

    public void addAccount() {
        addAccount(NEW_ACCOUNT_NAME);
    }

    public native void addAccount(String label);

    public String getAccountLabel() {
        return getAccountLabel(accountIndex);
    }

    public String getAccountLabel(int accountIndex) {
        String label = getSubaddressLabel(accountIndex, 0);
        if (label.equals(NEW_ACCOUNT_NAME)) {
            String address = getAddress(accountIndex);
            int len = address.length();
            label = address.substring(0, 6) + "\u2026" + address.substring(len - 6, len);
        }
        return label;
    }

    public String getSubaddressLabel(int addressIndex) {
        return getSubaddressLabel(accountIndex, addressIndex);
    }

    public native String getSubaddressLabel(int accountIndex, int addressIndex);

    public void setAccountLabel(String label) {
        setAccountLabel(accountIndex, label);
    }

    public void setAccountLabel(int accountIndex, String label) {
        setSubaddressLabel(accountIndex, 0, label);
    }

    public void setSubaddressLabel(int addressIndex, String label) {
        setSubaddressLabel(accountIndex, addressIndex, label);
        refreshHistory();
    }

    public native void setSubaddressLabel(int accountIndex, int addressIndex, String label);

    public native int getNumAccounts();

    public int getNumSubaddresses() {
        return getNumSubaddresses(accountIndex);
    }

    public native int getNumSubaddresses(int accountIndex);

    public String getNewSubaddress() {
        return getNewSubaddress(accountIndex);
    }

    public String getNewSubaddress(int accountIndex) {
        String timeStamp = new SimpleDateFormat("yyyy-MM-dd-HH:mm:ss", Locale.US).format(new Date());
        addSubaddress(accountIndex, timeStamp);
        String subaddress = getLastSubaddress(accountIndex);
        Timber.d("%d: %s", getNumSubaddresses(accountIndex) - 1, subaddress);
        return subaddress;
    }

    public native void addSubaddress(int accountIndex, String label);

    public String getLastSubaddress(int accountIndex) {
        return getSubaddress(accountIndex, getNumSubaddresses(accountIndex) - 1);
    }

    public Device getDeviceType() {
        int device = getDeviceTypeJ();
        return Device.values()[device + 1]; // mapping is monero+1=android
    }

    private native int getDeviceTypeJ();

    @Getter
    @Setter
    PocketChangeSetting pocketChangeSetting = PocketChangeSetting.of(false, 0);

    @Value(staticConstructor = "of")
    static public class PocketChangeSetting {
        boolean enabled;
        long amount;

        public String toPrefString() {
            return Long.toString((enabled ? 1 : -1) * amount);
        }

        static public PocketChangeSetting from(String prefString) {
            long value = Long.parseLong(prefString);
            return of(value > 0, Math.abs(value));
        }
    }
}
