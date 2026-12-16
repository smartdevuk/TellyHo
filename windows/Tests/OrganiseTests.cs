namespace TellyHo;

public static class OrganiseTests
{
    public static void Run()
    {
        var a = new Favourite("a", "TV", "", "Alpha", "Sport");
        var b = new Favourite("b", "TV", "", "Beta", "Sport");
        var c = new Favourite("c", "TV", "", "City", "Sport");
        var other = new Favourite("d", "TV", "", "Dock", "News");
        var missing = new Favourite("old", "TV", "", "Unavailable", "Sport");
        List<Favourite> saved = [b, missing, other];
        var draft = new OrganiseOrder(saved);
        if (draft.Insert([a, b, c, a], 1) != 2 || !draft.Entries.SequenceEqual([b, a, c, missing, other]))
            throw new InvalidOperationException("A group drop must add only new channels in provider order.");
        var selected = new HashSet<int> { 2, 0 };
        int[] visible = [0, 1, 2, 3, 4];
        if (draft.Drop(visible, selected, 5) != 3 || !draft.Entries.SequenceEqual([a, missing, other, b, c]))
            throw new InvalidOperationException("A downward drag must account for the selected rows' original slots.");
        if (draft.Drop(visible, new HashSet<int> { 4 }, 0) != 0 || !draft.Entries.SequenceEqual([c, a, missing, other, b]))
            throw new InvalidOperationException("A channel can be dropped above the first favourite.");
        var filtered = new OrganiseOrder(saved);
        if (filtered.Drop([0, 2], new HashSet<int> { 0 }, 2) != 2 ||
            !filtered.Entries.SequenceEqual([other, missing, b]))
            throw new InvalidOperationException("Filtered drags must leave hidden favourites in place.");
        if (draft.Gap([0, 3], 1) != 3 || draft.Gap([0, 3], 2) != 4 || draft.Gap([], 0) != 5)
            throw new InvalidOperationException("Filtered drop positions must map back to the full guide.");
        draft.Move(new HashSet<int> { 0 }, 4);
        draft.Move(new HashSet<int> { 0 }, 5);
        draft.Remove(new HashSet<int> { 2, 3 });
        if (!draft.Entries.SequenceEqual([a, missing, c]) || !saved.SequenceEqual([b, missing, other]))
            throw new InvalidOperationException("Edits must preserve unavailable entries and leave saved preferences untouched.");
    }
}
