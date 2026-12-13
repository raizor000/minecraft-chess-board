package ua.raizor.boardgames;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Game {
    public final Kind kind;
    public int[] board = new int[64];
    public int turn = 1;
    public int ep = -1;
    public int rights = 15;
    public int halfmoves;
    public int forced = -1;
    private Set<Integer> captured = new HashSet<Integer>();
    private final Map<String, Integer> repetitions = new HashMap<String, Integer>();

    public Game(Kind kind) {
        this.kind = kind;
        if (kind == Kind.CHESS) {
            int[] row = new int[]{4, 2, 3, 5, 6, 3, 2, 4};
            int x = 0;
            while (x < 8) {
                this.board[x] = row[x];
                this.board[8 + x] = 1;
                this.board[48 + x] = -1;
                this.board[56 + x] = -row[x];
                ++x;
            }
        } else {
            int i = 0;
            while (i < 64) {
                if ((i % 8 + i / 8) % 2 == 0) {
                    this.board[i] = i / 8 < 3 ? 1 : (i / 8 > 4 ? -1 : 0);
                }
                ++i;
            }
        }
        this.remember();
    }

    private Game(Game g) {
        this.kind = g.kind;
        this.board = (int[]) g.board.clone();
        this.turn = g.turn;
        this.ep = g.ep;
        this.rights = g.rights;
        this.halfmoves = g.halfmoves;
        this.forced = g.forced;
        this.captured = new HashSet<Integer>(g.captured);
    }

    public static int square(String s) {
        if (!s.matches("[a-h][1-8]")) {
            throw new IllegalArgumentException("Клетка: a1–h8");
        }
        return s.charAt(0) - 97 + 8 * (s.charAt(1) - 49);
    }

    public static String name(int i) {
        return "" + (char) (97 + i % 8) + (i / 8 + 1);
    }

    private static boolean inside(int x, int y) {
        return x >= 0 && x < 8 && y >= 0 && y < 8;
    }

    public List<Move> legal() {
        if (this.kind == Kind.CHECKERS) {
            return this.draughts();
        }
        ArrayList<Move> result = new ArrayList<Move>();
        for (Move m : this.pseudo()) {
            Game copy = new Game(this);
            copy.applyChess(m);
            if (copy.check(this.turn)) continue;
            result.add(m);
        }
        return result;
    }

    private List<Move> pseudo() {
        ArrayList<Move> ms = new ArrayList<Move>();
        int a = 0;
        while (a < 64) {
            if (this.board[a] * this.turn > 0) {
                int p = Math.abs(this.board[a]);
                int x = a % 8;
                int y = a / 8;
                if (p == 1) {
                    int b = a + 8 * this.turn;
                    if (b >= 0 && b < 64 && this.board[b] == 0) {
                        this.pawn(ms, a, b);
                        int c = a + 16 * this.turn;
                        if (y == (this.turn == 1 ? 1 : 6) && this.board[c] == 0) {
                            this.pawn(ms, a, c);
                        }
                    }
                    int[] dxs = new int[]{-1, 1};
                    for (int dx : dxs) {
                        if (Game.inside(x + dx, y + this.turn)) {
                            b = a + 8 * this.turn + dx;
                            if (this.board[b] * this.turn < 0 && Math.abs(this.board[b]) != 6 || b == this.ep && this.board[b - 8 * this.turn] == -this.turn) {
                                this.pawn(ms, a, b);
                            }
                        }
                    }
                } else {
                    int[][] ds;
                    if (p == 2) {
                        ds = new int[][]{{1, 2}, {2, 1}, {-1, 2}, {-2, 1}, {1, -2}, {2, -1}, {-1, -2}, {-2, -1}};
                    } else {
                        ds = new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
                    }
                    for (int[] d : ds) {
                        if (p == 3 && (d[0] == 0 || d[1] == 0)) continue;
                        if (p == 4 && (d[0] != 0 && d[1] != 0)) continue;
                        int step = 1;
                        while (step <= 7) {
                            int xx = x + d[0] * step;
                            int yy = y + d[1] * step;
                            if (!Game.inside(xx, yy)) break;
                            int b = xx + yy * 8;
                            if (this.board[b] * this.turn > 0 || Math.abs(this.board[b]) == 6) break;
                            ms.add(new Move(a, b, 0));
                            if (this.board[b] != 0 || p == 2 || p == 6) break;
                            ++step;
                        }
                    }
                    int home = this.turn == 1 ? 4 : 60;
                    int shift = this.turn == 1 ? 0 : 2;
                    if (p == 6 && a == home && !this.check(this.turn)) {
                        if ((this.rights & 1 << shift) != 0 && this.board[a + 3] == 4 * this.turn && this.board[a + 1] == 0 && this.board[a + 2] == 0 && !this.attacked(a + 1, -this.turn) && !this.attacked(a + 2, -this.turn)) {
                            ms.add(new Move(a, a + 2, 0));
                        }
                        if ((this.rights & 2 << shift) != 0 && this.board[a - 4] == 4 * this.turn && this.board[a - 1] == 0 && this.board[a - 2] == 0 && this.board[a - 3] == 0 && !this.attacked(a - 1, -this.turn) && !this.attacked(a - 2, -this.turn)) {
                            ms.add(new Move(a, a - 2, 0));
                        }
                    }
                }
            }
            ++a;
        }
        return ms;
    }

    private void pawn(List<Move> ms, int a, int b) {
        if (b / 8 == 0 || b / 8 == 7) {
            int[] promos = new int[]{5, 4, 3, 2};
            for (int p : promos) {
                ms.add(new Move(a, b, p));
            }
        } else {
            ms.add(new Move(a, b, 0));
        }
    }

    public boolean check(int side) {
        int i = 0;
        while (i < 64) {
            if (this.board[i] == 6 * side) {
                return this.attacked(i, -side);
            }
            ++i;
        }
        return true;
    }

    private boolean attacked(int sq, int side) {
        int a = 0;
        while (a < 64) {
            if (this.board[a] * side > 0) {
                int dx = sq % 8 - a % 8;
                int dy = sq / 8 - a / 8;
                int p = Math.abs(this.board[a]);
                if (p == 1 && dy == side && Math.abs(dx) == 1 || p == 2 && Math.abs(dx) * Math.abs(dy) == 2 || p == 6 && Math.max(Math.abs(dx), Math.abs(dy)) == 1) {
                    return true;
                }
                if (a != sq && ((p == 3 || p == 5) && Math.abs(dx) == Math.abs(dy) || (p == 4 || p == 5) && (dx == 0 || dy == 0))) {
                    int step = Integer.signum(dx) + 8 * Integer.signum(dy);
                    int b = a + step;
                    while (b != sq && this.board[b] == 0) {
                        b += step;
                    }
                    if (b == sq) {
                        return true;
                    }
                }
            }
            ++a;
        }
        return false;
    }

    private void applyChess(Move m) {
        int a = m.from();
        int b = m.to();
        int p = this.board[a];
        int taken = this.board[b];
        this.halfmoves = Math.abs(p) == 1 || taken != 0 ? 0 : this.halfmoves + 1;
        if (Math.abs(p) == 1 && b == this.ep) {
            this.board[b - 8 * this.turn] = 0;
        }
        this.board[b] = m.promotion() == 0 ? p : m.promotion() * this.turn;
        this.board[a] = 0;
        if (Math.abs(p) == 6) {
            this.rights &= this.turn == 1 ? 12 : 3;
            if (Math.abs(b - a) == 2) {
                int rook = b > a ? a + 3 : a - 4;
                this.board[b > a ? a + 1 : a - 1] = this.board[rook];
                this.board[rook] = 0;
            }
        }
        int[] touched = new int[]{a, b};
        for (int i : touched) {
            this.rights &= (switch (i) {
                case 7 -> 14;
                case 0 -> 13;
                case 63 -> 11;
                case 56 -> 7;
                default -> 15;
            });
        }
        this.ep = Math.abs(p) == 1 && Math.abs(b - a) == 16 ? (a + b) / 2 : -1;
        this.turn = -this.turn;
    }

    private List<Move> draughts() {
        ArrayList<Move> takes = new ArrayList<Move>();
        ArrayList<Move> quiet = new ArrayList<Move>();
        int a = 0;
        while (a < 64) {
            if (this.board[a] * this.turn > 0 && (this.forced < 0 || a == this.forced)) {
                boolean king = Math.abs(this.board[a]) == 2;
                int[] dxs = new int[]{-1, 1};
                for (int dx : dxs) {
                    int[] dys = new int[]{-1, 1};
                    for (int dy : dys) {
                        int enemy = -1;
                        int n = 1;
                        while (n < 8) {
                            int x = a % 8 + dx * n;
                            int y = a / 8 + dy * n;
                            if (!Game.inside(x, y)) break;
                            int b = x + 8 * y;
                            if (this.captured.contains(b) || this.board[b] * this.turn > 0) break;
                            if (this.board[b] * this.turn < 0) {
                                if (enemy >= 0) break;
                                enemy = b;
                            } else if (enemy >= 0) {
                                takes.add(new Move(a, b, 0));
                            } else if (this.forced < 0 && (king || dy == this.turn)) {
                                quiet.add(new Move(a, b, 0));
                            }
                            if (!king && (n == 2 || enemy < 0)) break;
                            ++n;
                        }
                    }
                }
            }
            ++a;
        }
        return takes.isEmpty() ? (this.forced >= 0 ? List.of() : quiet) : takes;
    }

    public void play(Move move) {
        if (!this.legal().contains(move)) {
            throw new IllegalArgumentException("Недопустимый ход");
        }
        if (this.kind == Kind.CHESS) {
            this.applyChess(move);
        } else {
            int a = move.from();
            int b = move.to();
            int step = Integer.signum(b % 8 - a % 8) + 8 * Integer.signum(b / 8 - a / 8);
            boolean take = false;
            int i = a + step;
            while (i != b) {
                if (this.board[i] * this.turn < 0) {
                    this.captured.add(i);
                    this.board[i] = 0;
                    take = true;
                }
                i += step;
            }
            this.board[b] = this.board[a];
            this.board[a] = 0;
            if (b / 8 == (this.turn == 1 ? 7 : 0)) {
                this.board[b] = 2 * this.turn;
            }
            this.halfmoves = take || Math.abs(this.board[b]) == 1 ? 0 : this.halfmoves + 1;
            this.forced = take ? b : -1;
            if (take && !this.draughts().isEmpty()) {
                return;
            }
            this.captured.clear();
            this.forced = -1;
            this.turn = -this.turn;
        }
        this.remember();
    }

    private String key() {
        int effectiveEp = this.ep;
        if (this.ep >= 0 && this.legal().stream().noneMatch(m -> m.to() == this.ep && Math.abs(this.board[m.from()]) == 1 && m.from() % 8 != m.to() % 8)) {
            effectiveEp = -1;
        }
        return Arrays.toString(this.board) + this.turn + ":" + this.rights + ":" + effectiveEp;
    }

    private void remember() {
        this.repetitions.merge(this.key(), 1, Integer::sum);
    }

    public String result() {
        if (this.legal().isEmpty()) {
            return this.kind == Kind.CHESS && !this.check(this.turn) ? "Ничья: пат" : "Победили " + (this.turn == 1 ? "чёрные" : "белые");
        }
        if (this.forced >= 0) {
            return null;
        }
        if (this.repetitions.getOrDefault(this.key(), 0) >= 3) {
            return "Ничья: троекратное повторение";
        }
        if (this.kind == Kind.CHESS) {
            if (this.halfmoves >= 100) {
                return "Ничья: 50 ходов";
            }
            ArrayList<Integer> pieces = new ArrayList<Integer>();
            int i = 0;
            while (i < 64) {
                if (this.board[i] != 0 && Math.abs(this.board[i]) != 6) {
                    pieces.add(i);
                }
                ++i;
            }
            if (pieces.isEmpty() || pieces.size() == 1 && Math.abs(this.board[pieces.get(0)]) <= 3 && Math.abs(this.board[pieces.get(0)]) >= 2) {
                return "Ничья: недостаточно материала";
            }
            if (!pieces.isEmpty() && pieces.stream().allMatch(idx -> Math.abs(this.board[idx]) == 3) && pieces.stream().map(idx -> (idx % 8 + idx / 8) % 2).distinct().count() == 1L) {
                return "Ничья: недостаточно материала";
            }
        }
        return null;
    }

    public static enum Kind {
        CHESS,
        CHECKERS;

    }

    public record Move(int from, int to, int promotion) {
    }
}
