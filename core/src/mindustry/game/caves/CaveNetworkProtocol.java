package mindustry.game.caves;

/** Internal parent/child protocol, not a public game or client protocol. */
public final class CaveNetworkProtocol{
    public static final int magic = 0x434e5331, version = 10;
    public static final int status = 1, issue = 2, revoke = 3, quit = 4, snapshot = 5, freeze = 6, resume = 7;
    public static final int inventory = 8, replaceInventory = 9, advance = 10, maxAdvanceTicks = 8;
    private CaveNetworkProtocol(){}
}
