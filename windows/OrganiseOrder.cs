namespace TellyHo;

// Work with the complete saved order, including unavailable channels and filtered-out rows.
internal sealed class OrganiseOrder(IEnumerable<Favourite> saved)
{
    public List<Favourite> Entries { get; private set; } = saved.ToList();

    public int Insert(IEnumerable<Favourite> channels, int gap)
    {
        var existing = Entries.ToHashSet();
        var added = channels.Where(existing.Add).ToList();
        Entries.InsertRange(gap, added);
        return added.Count;
    }

    public void Remove(IReadOnlySet<int> slots)
        => Entries = Entries.Where((_, index) => !slots.Contains(index)).ToList();

    public void Move(IReadOnlySet<int> slots, int destination)
    {
        if (slots.Count == 0 || destination < 0 || destination > Entries.Count - slots.Count) return;
        var block = Entries.Where((_, index) => slots.Contains(index)).ToList();
        Remove(slots);
        Entries.InsertRange(destination, block);
    }

    // Reorder only the visible slots, keeping filtered-out channels in their original positions.
    public int Drop(IReadOnlyList<int> visible, IReadOnlySet<int> slots, int gap)
    {
        int destination = gap - visible.Take(gap).Count(slots.Contains);
        var sorted = visible.Where(i => !slots.Contains(i)).Select(i => Entries[i]).ToList();
        sorted.InsertRange(destination, visible.Where(slots.Contains).Select(i => Entries[i]));
        for (int i = 0; i < visible.Count; i++) Entries[visible[i]] = sorted[i];
        return visible[destination];
    }

    public int Gap(IReadOnlyList<int> visible, int gap)
    {
        if (visible.Count == 0) return Entries.Count;
        return gap == visible.Count ? visible[^1] + 1 : visible[gap];
    }
}
